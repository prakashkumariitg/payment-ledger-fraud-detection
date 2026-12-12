package dev.prakash.ledger.common;

import java.util.List;
import java.util.Map;

import dev.prakash.ledger.risk.RiskDecision;

import org.springframework.stereotype.Component;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Converts values to and from Postgres jsonb columns. */
@Component
public class JsonColumns {

    private static final TypeReference<Map<String, String>> STRING_MAP = new TypeReference<>() { };
    private static final TypeReference<List<RiskDecision.Reason>> REASONS = new TypeReference<>() { };

    private final JsonMapper mapper;

    public JsonColumns(JsonMapper mapper) {
        this.mapper = mapper;
    }

    public String toJson(Map<String, String> map) {
        return mapper.writeValueAsString(map == null ? Map.of() : map);
    }

    public String reasonsToJson(List<RiskDecision.Reason> reasons) {
        return mapper.writeValueAsString(reasons == null ? List.of() : reasons);
    }

    public Map<String, String> toMap(String json) {
        return json == null ? Map.of() : mapper.readValue(json, STRING_MAP);
    }

    public List<RiskDecision.Reason> toReasons(String json) {
        return json == null ? List.of() : mapper.readValue(json, REASONS);
    }
}
