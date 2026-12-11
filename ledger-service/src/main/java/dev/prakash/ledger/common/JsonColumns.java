package dev.prakash.ledger.common;

import java.util.Map;

import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Converts metadata maps to and from Postgres jsonb columns. */
@Component
public class JsonColumns {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() { };

    private final JsonMapper mapper;

    public JsonColumns(JsonMapper mapper) {
        this.mapper = mapper;
    }

    public String toJson(Map<String, String> map) {
        return mapper.writeValueAsString(map == null ? Map.of() : map);
    }

    public Map<String, String> toMap(String json) {
        return json == null ? Map.of() : mapper.readValue(json, STRING_MAP);
    }
}
