package io.github.airajena.prahari.proto;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import prahari.grpc.v1.DecideRequest;
import prahari.grpc.v1.DecisionProto;

class ContractTest {

    /**
     * Callers were compiled against these names, numbers and types. A line in {@code v1-contract.txt} may
     * never change or go away; a new field or value gets a new line (05 §5.1).
     */
    @Test
    void nothingThatCallersRelyOnHasChanged() throws IOException {
        try (InputStream file = ContractTest.class.getResourceAsStream("/v1-contract.txt")) {
            List<String> agreed = new String(file.readAllBytes(), StandardCharsets.UTF_8)
                    .lines()
                    .toList();
            assertThat(describe(DecisionProto.getDescriptor())).isEqualTo(agreed);
        }
    }

    private static List<String> describe(FileDescriptor file) {
        List<String> lines = new ArrayList<>();
        file.getServices()
                .forEach(service -> service.getMethods()
                        .forEach(m -> lines.add("rpc " + m.getFullName() + "("
                                + m.getInputType().getFullName() + ") returns ("
                                + m.getOutputType().getFullName() + ")")));
        for (EnumDescriptor type : file.getEnumTypes()) {
            type.getValues().forEach(v -> lines.add(type.getFullName() + " " + v.getNumber() + " " + v.getName()));
        }
        for (Descriptor message : file.getMessageTypes()) {
            for (FieldDescriptor field : message.getFields()) {
                lines.add(message.getFullName() + " " + field.getNumber() + " " + field.getName() + " " + type(field));
            }
        }
        return lines;
    }

    private static String type(FieldDescriptor field) {
        String type = switch (field.getJavaType()) {
            case MESSAGE -> field.isMapField() ? "map" : field.getMessageType().getFullName();
            case ENUM -> field.getEnumType().getFullName();
            default -> field.getType().name().toLowerCase(Locale.ROOT);
        };
        return field.isRepeated() && !field.isMapField() ? "repeated " + type : type;
    }

    @Test
    void theApiSpecShowsExactlyThisFile() throws IOException {
        String spec = read("prahari.apiSpec");
        int from = spec.indexOf("```proto\n") + "```proto\n".length();
        assertThat(spec.substring(from, spec.indexOf("```", from))).isEqualTo(read("prahari.proto"));
    }

    private static String read(String property) throws IOException {
        return Files.readString(Path.of(System.getProperty(property))).replace("\r\n", "\n");
    }

    /** The simulator knows which requests are fraud. There must be no place to put that (FR-49). */
    @Test
    void aRequestHasNoRoomForALabel() {
        assertThat(DecideRequest.getDescriptor().getFields())
                .extracting(FieldDescriptor::getName)
                .noneMatch(name -> name.matches(".*(label|fraud|scenario|actor).*"));
    }
}
