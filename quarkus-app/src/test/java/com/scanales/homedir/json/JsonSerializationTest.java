package com.scanales.homedir.json;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.scanales.homedir.model.SystemError;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

@QuarkusTest
public class JsonSerializationTest {

  @Inject ObjectMapper mapper;

  @Test
  void serializationExcludesNulls() throws Exception {
    SystemError e = new SystemError();
    e.id = "e1";
    e.message = "Sample";
    String json = mapper.writeValueAsString(e);
    JsonNode node = mapper.readTree(json);
    assertFalse(node.has("stackTrace"));
  }

  @Test
  void unknownPropertiesFail() {
    String json = "{\"id\":\"e1\",\"message\":\"Test\",\"extra\":1}";
    assertThrows(
        UnrecognizedPropertyException.class, () -> mapper.readValue(json, SystemError.class));
  }
}
