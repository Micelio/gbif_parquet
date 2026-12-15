package io.github.jervenbolleman.gbif.parquet.rdf;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.PrimitiveIterator.OfInt;
import java.util.concurrent.Callable;
import java.util.stream.Stream;

import dev.hardwood.InputFile;
import dev.hardwood.metadata.LogicalType.TimestampType;
import dev.hardwood.metadata.PhysicalType;
import dev.hardwood.reader.ParquetFileReader;
import dev.hardwood.reader.RowReader;
import dev.hardwood.schema.ColumnProjection;
import dev.hardwood.s3.S3Source;
import dev.hardwood.schema.ColumnSchema;
import dev.hardwood.schema.FileSchema;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

@Command(name = "occurences-to-rdf", description = "Convert GBIF occurrence parquet files to RDF")
public class OccurencesToRdf implements Callable<Integer> {

	private static final byte[] PREFIXES = """
			PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
			PREFIX gbifocc: <https://www.gbif.org/occurrence/>
			PREFIX ogc: <http://www.opengis.net/rdf#>
			PREFIX gbifterm: <http://rs.gbif.org/terms/1.0/>
			PREFIX gbifds: <https://www.gbif.org/dataset/>
			PREFIX gbifpub: <https://www.gbif.org/publisher/>
			PREFIX dwc: <http://rs.tdwg.org/dwc/terms/>
			PREFIX dwciri:<http://rs.tdwg.org/dwc/iri/>
			PREFIX geo: <http://www.opengis.net/ont/geosparql#>
			PREFIX wdt: <http://www.wikidata.org/prop/direct/>
			PREFIX nl: <https://www.example.org/namedLocation/>
			PREFIX ccby4: <https://creativecommons.org/licenses/by/4.0/>
			PREFIX ccby4nc: <https://creativecommons.org/licenses/by-nc/4.0/>
			PREFIX cc0: <https://creativecommons.org/publicdomain/zero/1.0/>
			PREFIX rdfs: <http://www.w3.org/2000/01/rdf-schema#>
			PREFIX osmrel: <https://www.openstreetmap.org/relation/>
				""".getBytes(UTF_8);
	
	private static final byte[] GBIF_SPECIES_PREFIX="PREFIX taxon: <https://www.gbif.org/species/>\n".getBytes(UTF_8);
	private static final byte[] COL_SPECIES_PREFIX="PREFIX taxon: <https://www.catalogueoflife.org/data/taxon/>\n".getBytes(UTF_8);
	private static final System.Logger log = System.getLogger(OccurencesToRdf.class.getName());

	@Option(names = { "--year" }, description = "Year", required = true)
	public String year;

	@Option(names = { "--month" }, description = "Month", required = true)
	public String month;

	@Option(names = { "--output", "-o" }, description = "Where to write to")
	public File output = new File("/dev/stdout");

	@Option(names = { "--s3secret" }, description = "S3 Secret for the User that has access to the files/bucket")
	public String s3secret;

	@Option(names = { "--s3user" }, description = "S3 User that has access to the files/bucket")
	public String s3user;

	@Option(names = { "-d", "--aws" }, description = "Retrieve read parquet files from AWS S3", defaultValue = "false")
	public boolean useS3 = false;

	//Set to true if Catalogue of Life identifiers are used.
	private boolean colTaxa;

	public static void main(String[] args) {
		int exitCode = new CommandLine(new OccurencesToRdf()).execute(args);
		System.exit(exitCode);
	}

	@Override
	public Integer call() throws Exception {
		int yearI = 0;
		int monthI = 0;
		if (year == null || year.isEmpty() || Integer.parseInt(year) < 2000 || Integer.parseInt(year) > 2100) {
			log.log(Level.ERROR, "Year value is missing or invalid");
			return 1;
		} else {
			yearI = Integer.parseInt(year);
		}
		if (month == null || month.isEmpty() || Integer.parseInt(month) < 0 || Integer.parseInt(month) > 12) {
			log.log(Level.ERROR, "Month value is missing or invalid");
			return 1;
		} else {
			monthI = Integer.parseInt(month);
		}
		if ((monthI > 7 && yearI == 2026) || yearI > 2026) {
			colTaxa = true;
			log.log(Level.INFO, "Taxon identifiers are Catalogue of Life not GBIF backbone");
		}
		if (useS3) {
			AwsOpenDataLocations closestS3Location = AwsOpenDataLocations.findClosestS3Location();
			log.log(Level.INFO, "Closest S3 location: " + closestS3Location.getLocation());
			List<String> files = closestS3Location.list(year, month);
			log.log(Level.INFO, "Would parse " + files.size() + " files");
			String bucket = closestS3Location.getBucket();
			try (S3Source s3 = S3Source.builder().anonymous().region(closestS3Location.getLocation()).build()) {
				Stream<InputFile> inputs = files.stream().<InputFile>map(key -> s3.inputFile(bucket, key));
				return convertFiles(inputs, this::convertFile);
			}
		} else {
			try (Stream<Path> list = Files.list(Path.of("./" + year + "/" + month))) {
				return convertFiles(list, this::convertFile);
			} catch (IOException e) {
				return 1;
			}
		}
	}

	@FunctionalInterface
	private interface FileConverter<T> {
		int convert(T file, Instant start, OutputStream fos);
	}

	private <T> int convertFiles(Stream<T> list, FileConverter<T> converter) {
		try (OutputStream fos = new FileOutputStream(output)) {
			printPrefixes(fos);

			Instant start = Instant.now();
			OfInt iter = list.mapToInt((f) -> converter.convert(f, start, fos)).iterator();
			while (iter.hasNext()) {
				int result = iter.nextInt();
				if (result != 0) {
					return result;
				}
			}
			return 0;
		} catch (IOException e) {
			return 1;
		}
	}

	int convertFile(Path path1, Instant start, OutputStream fos) {
		try {
			while (Files.isSymbolicLink(path1)) {
				path1 = Files.readSymbolicLink(path1);
			}
		} catch (IOException e) {
			log.log(Level.ERROR, "Error resolving symbolic link: " + path1, e);
			return 4;
		}
		return convertFile(InputFile.of(path1), start, fos);
	}

	int convertFile(InputFile inf, Instant start, OutputStream fos) {
		Map<KnownColumns, Integer> knownColumnsMap = new EnumMap<>(KnownColumns.class);
		String name = inf.name();
		try (InputFile input = inf; ParquetFileReader reader = ParquetFileReader.open(input)) {
			Instant startFile = Instant.now();
			FileSchema schema = reader.getFileSchema();
			mapKnownColumnsToIds(knownColumnsMap, schema);
			try (RowReader rows = reader.buildRowReader()
					.projection(ColumnProjection.columns(
							Arrays.stream(KnownColumns.values()).map(KnownColumns::columnName).toArray(String[]::new)))
					.build()) {
				boolean gbifid = schema.getColumn(KnownColumns.gbifid.columnName()).type() == PhysicalType.INT64;
				boolean taxonIsInt = schema.getColumn(KnownColumns.taxonkey.columnName()).type() == PhysicalType.INT32 && !colTaxa;
				boolean dateIsInUtC = schema.getColumn(KnownColumns.eventdate.columnName()).logicalType() instanceof TimestampType tt && tt.isAdjustedToUTC();
				if (colTaxa) {
					log.log(Level.DEBUG, "Taxa is an String and Catalogue of Life");
				} else if (taxonIsInt) {
					log.log(Level.DEBUG, "Taxa is an integer");
				} else {
					log.log(Level.DEBUG, "Taxa is an String");
				}
				var toTtl = new RowToTurtle(knownColumnsMap);
				toTtl.convertRows(rows, fos, taxonIsInt, gbifid, dateIsInUtC, colTaxa);
			}
			logTime(name, start, startFile);
		} catch (IOException e) {
			log.log(Level.ERROR, "Error reading file: " + name, e);
			return 2;
		} catch (NoSuchAlgorithmException e) {
			log.log(Level.ERROR, "NoSuchAlgorithmException: " + name, e);
			return 3;
		}
		return 0;
	}

	private void logTime(String name, Instant start, Instant startFile) {
		Instant end = Instant.now();
		Duration forFile = Duration.between(startFile, end);
		Duration forAll = Duration.between(start, end);
		System.err.println("Converted " + name + " in " + forFile + " total " + forAll);
	}

	private void printPrefixes(OutputStream os) throws IOException {

		os.write(PREFIXES);
		if (colTaxa) {
			os.write(COL_SPECIES_PREFIX);
		} else {
			os.write(GBIF_SPECIES_PREFIX);
		}
	}

	private void mapKnownColumnsToIds(Map<KnownColumns, Integer> knownColumnsMap, FileSchema schema) {
		for (int i = 0; i < schema.getColumnCount(); i++) {
			ColumnSchema column = schema.getColumn(i);
			KnownColumns kc = KnownColumns.fromColumnName(column.fieldPath().topLevelName());
			if (kc != null) {
				knownColumnsMap.put(kc, i);
			}
		}
	}
}
