package io.github.mangi.nexo.agent.gateway.allin;

import org.junit.Test;
import static org.junit.Assert.*;

public final class AllInProtocolTest {
    @Test public void responsesRequestRetainsInstructionsAndToolCalls() throws Exception {
        String chat = AllInProtocol.responsesToChat("""
                {"model":"vendor/model","instructions":"Be concise","input":[{"role":"user","content":[{"type":"input_text","text":"hi"}]}],"tools":[{"type":"function","name":"lookup","parameters":{"type":"object"}}],"max_output_tokens":222}
                """);
        assertTrue(chat, chat.contains("Be concise"));
        assertTrue(chat, chat.contains("lookup"));
        assertTrue(chat, chat.contains("max_tokens"));
        assertTrue(chat, chat.contains("hi"));
    }

    @Test public void anthropicRequestRetainsSystemSamplingAndTools() throws Exception {
        String chat = AllInProtocol.messagesToChat("""
                {"model":"vendor/model","system":"Follow policy","max_tokens":333,"temperature":0.25,"messages":[{"role":"user","content":[{"type":"text","text":"hello"}]}],"tools":[{"name":"lookup","description":"search","input_schema":{"type":"object"}}]}
                """);
        assertTrue(chat, chat.contains("Follow policy"));
        assertTrue(chat, chat.contains("lookup"));
        assertTrue(chat, chat.contains("333"));
        assertTrue(chat, chat.contains("0.25"));
    }

    @Test public void responseAdaptersProduceProtocolSpecificShapes() throws Exception {
        String chat = "{\"id\":\"chatcmpl-test\",\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"hello\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":3,\"total_tokens\":5}}";
        String response = AllInProtocol.response(chat, "vendor/model", false);
        String message = AllInProtocol.response(chat, "vendor/model", true);
        assertTrue(response, response.contains("\"object\":\"response\""));
        assertTrue(response, response.contains("output_text"));
        assertTrue(message, message.contains("\"type\":\"message\""));
        assertTrue(message, message.contains("\"stop_reason\":\"end_turn\""));
    }

    @Test public void streamingMessagesEndsWithProtocolStopEvents() throws Exception {
        AllInProtocol.MessagesStream stream = new AllInProtocol.MessagesStream("vendor/model");
        String chunk = "{\"choices\":[{\"delta\":{\"content\":\"hello\"},\"finish_reason\":null}]}";
        String events = String.join("", stream.chunk(chunk)) + String.join("", stream.chunk(
                "{\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}")) + String.join("", stream.end());
        assertTrue(events, events.contains("event: message_start"));
        assertTrue(events, events.contains("event: content_block_delta"));
        assertTrue(events, events.contains("event: message_stop"));
        assertFalse(stream.failed());
    }

    @Test public void streamingResponsesConvertsChatFramesAndEmitsCompletion() throws Exception {
        String source = "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"vendor/model\",\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"vendor/model\",\"choices\":[{\"index\":0,\"delta\":{\"content\":\"hello\"},\"finish_reason\":null}]}\n\n"
                + "data: {\"id\":\"chatcmpl-test\",\"object\":\"chat.completion.chunk\",\"model\":\"vendor/model\",\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
        String converted = new String(AllInProtocol.responsesStream(
                new java.io.ByteArrayInputStream(source.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                "vendor/model").readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(converted, converted.contains("response.created"));
        assertTrue(converted, converted.contains("response.output_text.delta"));
        assertTrue(converted, converted.contains("response.completed"));
    }

    @Test public void boundedJsonRejectsDuplicateKeysMalformedInputAndDeepNesting() {
        assertThrows(IllegalArgumentException.class, () -> AllInProtocol.validateJson("{\"x\":1,\"x\":2}"));
        assertThrows(IllegalArgumentException.class, () -> AllInProtocol.validateJson("{broken}"));
        assertThrows(IllegalArgumentException.class, () -> AllInProtocol.validateJson("{".repeat(27) + "0" + "}".repeat(27)));
    }

    @Test public void chatSamplingLimitIsCarriedWithoutChangingOtherFields() throws Exception {
        String normalized = AllInProtocol.normalizeChatRequest("""
                {"model":"vendor/model","max_tokens":512,"messages":[{"role":"user","content":"hello"}]}
                """);
        assertTrue(normalized, normalized.contains("_nexo_gateway_max_tokens"));
        assertFalse(normalized, normalized.contains("\"max_tokens\""));
        assertTrue(normalized, normalized.contains("hello"));
        assertThrows(IllegalArgumentException.class, () -> AllInProtocol.normalizeChatRequest(
                "{\"messages\":[{\"role\":\"user\",\"content\":\"x\"}],\"max_tokens\":0}"));
    }
}
