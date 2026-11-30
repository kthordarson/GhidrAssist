package ghidrassist.apiprovider;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Translation helpers for the OpenAI Responses API (/v1/responses).
 * Converts Chat Completions style messages/tools into Responses API input and
 * converts Responses API output back into Chat Completions shaped JSON so callers
 * of FunctionCallingProvider don't need to know which endpoint was used.
 */
public final class ResponsesApiSupport {
    private static final Gson gson = new Gson();

    private ResponsesApiSupport() {}

    public record ParsedResponse(String textContent, JsonArray toolCalls, String finishReason) {}

    /** Translate ChatMessages into a Responses API "input" array. */
    public static JsonArray translateMessages(List<ChatMessage> messages) {
        JsonArray inputItems = new JsonArray();
        if (messages == null) {
            return inputItems;
        }

        for (ChatMessage message : messages) {
            if (message == null || message.getRole() == null) {
                continue;
            }
            String role = message.getRole();
            String content = message.getContent();

            if (ChatMessage.ChatMessageRole.SYSTEM.equals(role)) {
                if (content != null && !content.isEmpty()) {
                    inputItems.add(textMessage("developer", "input_text", content));
                }
            } else if (ChatMessage.ChatMessageRole.USER.equals(role)) {
                if (content != null && !content.isEmpty()) {
                    inputItems.add(textMessage("user", "input_text", content));
                }
            } else if (ChatMessage.ChatMessageRole.ASSISTANT.equals(role)) {
                JsonArray toolCalls = message.getToolCalls();
                if (toolCalls != null) {
                    for (JsonElement el : toolCalls) {
                        if (el.isJsonObject()) {
                            JsonObject item = translateToolCall(el.getAsJsonObject());
                            if (item != null) {
                                inputItems.add(item);
                            }
                        }
                    }
                }
                if (content != null && !content.isEmpty()) {
                    inputItems.add(textMessage("assistant", "output_text", content));
                }
            } else if (ChatMessage.ChatMessageRole.TOOL.equals(role)
                    || ChatMessage.ChatMessageRole.FUNCTION.equals(role)) {
                // Always emit tool results; dropping them orphans function_call items (HTTP 400).
                JsonObject item = new JsonObject();
                item.addProperty("type", "function_call_output");
                if (message.getToolCallId() != null && !message.getToolCallId().isEmpty()) {
                    item.addProperty("call_id", message.getToolCallId());
                }
                item.addProperty("output", content != null ? content : "");
                inputItems.add(item);
            }
        }

        sanitize(inputItems);
        return inputItems;
    }

    private static JsonObject textMessage(String role, String partType, String text) {
        JsonObject item = new JsonObject();
        item.addProperty("role", role);
        JsonArray contentArray = new JsonArray();
        JsonObject part = new JsonObject();
        part.addProperty("type", partType);
        part.addProperty("text", text);
        contentArray.add(part);
        item.add("content", contentArray);
        return item;
    }

    private static JsonObject translateToolCall(JsonObject toolCall) {
        JsonObject function = toolCall.has("function") && toolCall.get("function").isJsonObject()
                ? toolCall.getAsJsonObject("function")
                : null;

        String callId = stringOrNull(toolCall, "id");
        if (callId == null) {
            callId = stringOrNull(toolCall, "call_id");
        }
        String name = function != null ? stringOrNull(function, "name") : stringOrNull(toolCall, "name");

        JsonElement argsEl = function != null && function.has("arguments") ? function.get("arguments")
                : toolCall.get("arguments");
        String arguments = null;
        if (argsEl != null && !argsEl.isJsonNull()) {
            arguments = argsEl.isJsonPrimitive() ? argsEl.getAsString() : gson.toJson(argsEl);
        }

        JsonObject item = new JsonObject();
        item.addProperty("type", "function_call");
        if (callId != null && !callId.isEmpty()) {
            item.addProperty("call_id", callId);
        }
        if (name != null && !name.isEmpty()) {
            item.addProperty("name", name);
        }
        item.addProperty("arguments", arguments != null && !arguments.isEmpty() ? arguments : "{}");
        return item;
    }

    private static String stringOrNull(JsonObject obj, String key) {
        if (!obj.has(key) || obj.get(key).isJsonNull() || !obj.get(key).isJsonPrimitive()) {
            return null;
        }
        return obj.get(key).getAsString();
    }

    /** Add placeholder outputs for any function_call without a matching function_call_output. */
    private static void sanitize(JsonArray inputItems) {
        Map<String, Integer> callIds = new LinkedHashMap<>();
        Set<String> outputIds = new HashSet<>();
        for (int i = 0; i < inputItems.size(); i++) {
            JsonObject item = inputItems.get(i).getAsJsonObject();
            String type = stringOrNull(item, "type");
            String callId = stringOrNull(item, "call_id");
            if (callId == null || callId.isEmpty()) {
                continue;
            }
            if ("function_call".equals(type)) {
                callIds.put(callId, i);
            } else if ("function_call_output".equals(type)) {
                outputIds.add(callId);
            }
        }
        for (String callId : callIds.keySet()) {
            if (!outputIds.contains(callId)) {
                JsonObject placeholder = new JsonObject();
                placeholder.addProperty("type", "function_call_output");
                placeholder.addProperty("call_id", callId);
                placeholder.addProperty("output", "Error: Tool execution result was lost.");
                inputItems.add(placeholder);
            }
        }
    }

    /** Translate Chat Completions style tool definitions into Responses API tools. */
    @SuppressWarnings("unchecked")
    public static JsonArray translateTools(List<Map<String, Object>> tools) {
        JsonArray result = new JsonArray();
        if (tools == null) {
            return result;
        }
        for (Map<String, Object> tool : tools) {
            if (!"function".equals(tool.get("type"))) {
                continue;
            }
            Map<String, Object> function = (Map<String, Object>) tool.get("function");
            if (function == null) {
                continue;
            }
            JsonObject t = new JsonObject();
            t.addProperty("type", "function");
            t.addProperty("name", (String) function.get("name"));
            t.addProperty("description", (String) function.get("description"));
            Object parameters = function.get("parameters");
            if (parameters != null) {
                t.add("parameters", gson.toJsonTree(parameters));
            }
            if (function.get("strict") instanceof Boolean strict) {
                t.addProperty("strict", strict);
            }
            result.add(t);
        }
        return result;
    }

    /** Parse a (non-streaming) Responses API response body. */
    public static ParsedResponse parse(JsonObject responseData) {
        StringBuilder text = new StringBuilder();
        JsonArray toolCalls = new JsonArray();
        String finishReason = "stop";

        JsonArray output = responseData.has("output") && responseData.get("output").isJsonArray()
                ? responseData.getAsJsonArray("output") : new JsonArray();

        for (JsonElement el : output) {
            if (!el.isJsonObject()) {
                continue;
            }
            JsonObject item = el.getAsJsonObject();
            String type = stringOrNull(item, "type");

            if ("message".equals(type) && item.has("content") && item.get("content").isJsonArray()) {
                for (JsonElement partEl : item.getAsJsonArray("content")) {
                    if (!partEl.isJsonObject()) {
                        continue;
                    }
                    JsonObject part = partEl.getAsJsonObject();
                    String partType = stringOrNull(part, "type");
                    if (("output_text".equals(partType) || "text".equals(partType)) && part.has("text")) {
                        text.append(part.get("text").getAsString());
                    }
                }
            } else if ("function_call".equals(type)) {
                JsonObject toolCall = new JsonObject();
                String callId = stringOrNull(item, "call_id");
                toolCall.addProperty("id", callId != null ? callId : stringOrNull(item, "id"));
                toolCall.addProperty("type", "function");

                JsonObject function = new JsonObject();
                function.addProperty("name", stringOrNull(item, "name"));
                JsonElement args = item.get("arguments");
                if (args == null || args.isJsonNull()) {
                    function.addProperty("arguments", "{}");
                } else if (args.isJsonPrimitive() && args.getAsJsonPrimitive().isString()) {
                    function.addProperty("arguments", args.getAsString());
                } else {
                    function.addProperty("arguments", gson.toJson(args));
                }
                toolCall.add("function", function);
                toolCalls.add(toolCall);
                finishReason = "tool_calls";
            }
        }

        if ("incomplete".equals(stringOrNull(responseData, "status"))) {
            finishReason = "length";
            if (responseData.has("incomplete_details") && responseData.get("incomplete_details").isJsonObject()) {
                String reason = stringOrNull(responseData.getAsJsonObject("incomplete_details"), "reason");
                if (reason != null) {
                    finishReason = "max_output_tokens".equals(reason) ? "length" : reason;
                }
            }
        }

        return new ParsedResponse(text.toString(), toolCalls, finishReason);
    }

    /** Wrap a parsed response in Chat Completions response JSON. */
    public static String toChatCompletionJson(ParsedResponse parsed, String model) {
        JsonObject message = new JsonObject();
        message.addProperty("role", "assistant");
        message.addProperty("content", parsed.textContent());
        if (!parsed.toolCalls().isEmpty()) {
            message.add("tool_calls", parsed.toolCalls());
        }

        JsonObject choice = new JsonObject();
        choice.add("message", message);
        choice.addProperty("finish_reason", parsed.finishReason());
        choice.addProperty("index", 0);
        JsonArray choices = new JsonArray();
        choices.add(choice);

        JsonObject full = new JsonObject();
        full.addProperty("id", "chatcmpl-responses-" + System.currentTimeMillis());
        full.addProperty("object", "chat.completion");
        full.addProperty("created", System.currentTimeMillis() / 1000);
        full.addProperty("model", model);
        full.add("choices", choices);
        return gson.toJson(full);
    }
}
