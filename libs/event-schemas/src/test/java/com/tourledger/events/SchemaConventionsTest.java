package com.tourledger.events;

import com.tourledger.events.common.Money;
import org.apache.avro.Schema;
import org.apache.avro.io.BinaryDecoder;
import org.apache.avro.io.BinaryEncoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.EncoderFactory;
import org.apache.avro.specific.SpecificDatumReader;
import org.apache.avro.specific.SpecificDatumWriter;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Governance-as-code for the event catalogue. These rules are what make FULL_TRANSITIVE compatibility in
 * Schema Registry achievable in practice; breaking one of them fails the build long before a deploy fails.
 */
class SchemaConventionsTest {

    private static final Path AVRO_ROOT = Path.of("src", "main", "avro");
    private static final List<String> SHARED_TYPES_IN_ORDER = List.of(
            "common/EventMetadata.avsc", "common/Money.avsc", "common/SupplierType.avsc", "common/BookingLine.avsc");

    /** Message schemas (events + commands), keyed by file path. */
    private static Map<Path, Schema> messageSchemas;

    @BeforeAll
    static void parseAllSchemas() throws IOException {
        Schema.Parser parser = new Schema.Parser();
        for (String shared : SHARED_TYPES_IN_ORDER) {
            parser.parse(AVRO_ROOT.resolve(shared).toFile());
        }
        try (Stream<Path> files = Files.walk(AVRO_ROOT)) {
            List<Path> messages = files
                    .filter(p -> p.toString().endsWith(".avsc"))
                    .filter(p -> !AVRO_ROOT.relativize(p).toString().replace('\\', '/').startsWith("common/"))
                    .sorted()
                    .toList();
            var parsed = new java.util.LinkedHashMap<Path, Schema>();
            for (Path p : messages) {
                parsed.put(p, parser.parse(p.toFile()));
            }
            messageSchemas = parsed;
        }
    }

    @Test
    void catalogueContainsAllMessages() {
        // 4 booking events, 2 payment commands, 3 payment events, 2 ledger events
        assertThat(messageSchemas).hasSizeGreaterThanOrEqualTo(11);
    }

    @TestFactory
    Stream<DynamicTest> everyMessageStartsWithMetadataEnvelope() {
        return messageSchemas.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getValue().getName(), () -> {
            Schema.Field first = e.getValue().getFields().getFirst();
            assertThat(first.name()).isEqualTo("metadata");
            assertThat(first.schema().getFullName()).isEqualTo("com.tourledger.events.common.EventMetadata");
        }));
    }

    @TestFactory
    Stream<DynamicTest> namespaceMatchesFolderAndMessageKind() {
        return messageSchemas.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getValue().getName(), () -> {
            String folder = e.getKey().getParent().getFileName().toString();
            String ns = e.getValue().getNamespace();
            assertThat(ns).matches("com\\.tourledger\\.(events|commands)\\." + folder);
            assertThat(e.getKey().getFileName().toString()).isEqualTo(e.getValue().getName() + ".avsc");
        }));
    }

    @TestFactory
    Stream<DynamicTest> optionalFieldsAreNullFirstUnionsWithNullDefault() {
        return allNamedTypes().stream().filter(s -> s.getType() == Schema.Type.RECORD)
                .flatMap(record -> record.getFields().stream()
                        .filter(f -> f.schema().getType() == Schema.Type.UNION)
                        .map(f -> DynamicTest.dynamicTest(record.getName() + "." + f.name(), () -> {
                            assertThat(f.schema().getTypes().getFirst().getType())
                                    .as("optional fields must be [\"null\", T] so the default can be null")
                                    .isEqualTo(Schema.Type.NULL);
                            assertThat(f.hasDefaultValue()).as("optional field needs a default for FULL compatibility").isTrue();
                        })));
    }

    @TestFactory
    Stream<DynamicTest> everyEnumHasAnUnknownDefault() {
        return allNamedTypes().stream().filter(s -> s.getType() == Schema.Type.ENUM)
                .map(e -> DynamicTest.dynamicTest(e.getName(), () -> {
                    assertThat(e.getEnumDefault()).isEqualTo("UNKNOWN");
                    assertThat(e.getEnumSymbols().getFirst()).isEqualTo("UNKNOWN");
                }));
    }

    @TestFactory
    Stream<DynamicTest> everyMessageIsDocumented() {
        return messageSchemas.values().stream().map(s -> DynamicTest.dynamicTest(s.getName(), () ->
                assertThat(s.getDoc()).as("event catalogue entries must explain themselves").isNotBlank()));
    }

    @Test
    void generatedClassesRoundTripThroughBinaryEncoding() throws IOException {
        Money original = Money.newBuilder().setAmountMinor(125_050L).setCurrency("EUR").build();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        BinaryEncoder encoder = EncoderFactory.get().binaryEncoder(out, null);
        new SpecificDatumWriter<>(Money.class).write(original, encoder);
        encoder.flush();

        BinaryDecoder decoder = DecoderFactory.get().binaryDecoder(out.toByteArray(), null);
        Money copy = new SpecificDatumReader<>(Money.class).read(null, decoder);

        assertThat(copy).isEqualTo(original);
    }

    /** Every record/enum reachable from the message schemas, de-duplicated by full name. */
    private static List<Schema> allNamedTypes() {
        Map<String, Schema> seen = new java.util.LinkedHashMap<>();
        messageSchemas.values().forEach(s -> collect(s, seen));
        return new ArrayList<>(seen.values());
    }

    private static void collect(Schema schema, Map<String, Schema> seen) {
        switch (schema.getType()) {
            case RECORD -> {
                if (seen.putIfAbsent(schema.getFullName(), schema) == null) {
                    schema.getFields().forEach(f -> collect(f.schema(), seen));
                }
            }
            case ENUM -> seen.putIfAbsent(schema.getFullName(), schema);
            case UNION -> schema.getTypes().forEach(t -> collect(t, seen));
            case ARRAY -> collect(schema.getElementType(), seen);
            case MAP -> collect(schema.getValueType(), seen);
            default -> { /* primitives carry no conventions */ }
        }
    }
}
