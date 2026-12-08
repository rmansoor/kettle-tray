package io.github.rmansoor.tray;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.networknt.schema.JsonSchema;
import com.networknt.schema.JsonSchemaFactory;
import com.networknt.schema.SchemaValidatorsConfig;
import com.networknt.schema.SpecVersion;
import com.networknt.schema.ValidationMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

/** Validates JSON bodies against the schemas in ../api/openapi.yaml, so server and contract can't drift. */
public final class ContractValidator {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final JsonNode SPEC = load();
  private static final JsonSchemaFactory FACTORY = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012);

  private ContractValidator() {}

  private static JsonNode load() {
    try {
      return new ObjectMapper(new YAMLFactory()).readTree(Files.readString(Path.of("../api/openapi.yaml")));
    } catch (IOException e) {
      throw new UncheckedIOException("run the tests from server/ so ../api/openapi.yaml is found", e);
    }
  }

  /** A named component schema, e.g. {@code Lease}. */
  public static void assertMatches(String componentSchema, String body) {
    ObjectNode root = JSON.createObjectNode();
    root.put("$ref", "#/components/schemas/" + componentSchema);
    check(componentSchema, root, body);
  }

  /** The inline JSON response schema of an operation, e.g. GET /workers 200. */
  public static void assertMatchesResponse(String path, String method, int status, String body) {
    JsonNode schema = SPEC.path("paths").path(path).path(method).path("responses").path(String.valueOf(status))
        .path("content").path("application/json").path("schema");
    assertThat(schema.isMissingNode()).as("schema for %s %s %d", method, path, status).isFalse();
    check(method + " " + path + " " + status, ((ObjectNode) schema).deepCopy(), body);
  }

  private static void check(String what, ObjectNode schemaRoot, String body) {
    schemaRoot.put("$schema", "https://json-schema.org/draft/2020-12/schema");
    schemaRoot.set("components", SPEC.get("components"));
    SchemaValidatorsConfig config = SchemaValidatorsConfig.builder().formatAssertionsEnabled(true).build();
    JsonSchema schema = FACTORY.getSchema(schemaRoot, config);
    try {
      Set<ValidationMessage> errors = schema.validate(JSON.readTree(body));
      assertThat(errors.stream().map(ValidationMessage::getMessage).collect(Collectors.toList()))
          .as("%s does not match the contract; body: %s", what, body)
          .isEmpty();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
