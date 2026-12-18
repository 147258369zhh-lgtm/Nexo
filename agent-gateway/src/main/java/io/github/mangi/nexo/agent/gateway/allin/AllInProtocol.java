package io.github.mangi.nexo.agent.gateway.allin;

import io.github.mangi.nexo.agent.gateway.allin.json.JSONObject;
import java.io.InputStream;
import java.util.List;

/** String boundary keeps the upstream JSON implementation private to the protocol adapter. */
public final class AllInProtocol {
    private AllInProtocol() {}

    public static void validateJson(String json) {
        new BoundedStrictJson(json).run();
    }

    public static String responsesToChat(String json) throws Exception {
        return ResponsesBridge.toChat(new JSONObject(json)).toString();
    }

    public static String messagesToChat(String json) throws Exception {
        return AnthropicBridge.requestToOpenAI(new JSONObject(json)).toString();
    }

    public static String normalizeChatRequest(String json) throws Exception {
        JSONObject request = new JSONObject(json);
        if (request.optJSONArray("messages") == null || request.getJSONArray("messages").length() == 0)
            throw new IllegalArgumentException("messages must not be empty");
        request.remove("_nexo_gateway_max_tokens");
        String limitKey = request.has("max_completion_tokens") ? "max_completion_tokens" : "max_tokens";
        if (request.has(limitKey) && !request.isNull(limitKey)) {
            Object value = request.opt(limitKey);
            if (!(value instanceof Number) || !Double.isFinite(((Number) value).doubleValue())
                    || ((Number) value).doubleValue() <= 0 || ((Number) value).doubleValue() > Integer.MAX_VALUE
                    || ((Number) value).doubleValue() != Math.floor(((Number) value).doubleValue()))
                throw new IllegalArgumentException("max_tokens must be a positive integer");
            request.put("_nexo_gateway_max_tokens", ((Number) value).intValue());
        }
        request.remove("max_tokens");
        request.remove("max_completion_tokens");
        return request.toString();
    }

    public static String response(String chat, String model, boolean messages) throws Exception {
        JSONObject value = new JSONObject(chat);
        return (messages ? AnthropicBridge.responseToAnthropic(value, model)
                : ResponsesBridge.chatResponseToResponses(value, model)).toString();
    }

    public static InputStream responsesStream(InputStream chat, String model) {
        return ResponsesBridge.chatStreamToResponses(chat, model);
    }

    public static final class MessagesStream {
        private final AnthropicBridge.StreamState state;
        public MessagesStream(String model) { state = new AnthropicBridge.StreamState(model); }
        public List<String> chunk(String json) { return state.onChunk(new JSONObject(json)); }
        public List<String> end() { return state.onEnd(); }
        public List<String> error() { return state.onError("The selected provider request failed"); }
        public boolean failed() { return state.isFailed(); }
    }
}
