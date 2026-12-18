package lovable_clone.llm;

import lombok.extern.slf4j.Slf4j;
import lovable_clone.entity.ChatEvent;
import lovable_clone.entity.ChatMessage;
import lovable_clone.enums.ChatEventType;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class LlmResponseParser {
    /**
     * Regex Breakdown:
     * Group 1: Opening Tag (<tag ...>)
     * Group 2: Tag Name (message|file|tool)
     * Group 3: Attributes part (e.g., ' path="foo"' or ' args="a,b"')
     * Group 4: Content (The stuff inside)
     * Group 5: Closing Tag (</tag>)
     */

    private static final Pattern GENERIC_TAG_PATTERN = Pattern.compile(
            "(<(message|file|tool)([^>]*)>)([\\s\\S]*?)(</\\2>)",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    // Helper to extract specific attributes (path="..." or args="...") from Group 3
    private static final Pattern ATTRIBUTE_PATTERN = Pattern.compile(
            "(path|args)=\"([^\"]+)\""
    );

    // Some models leak fragments of their own tool-call markup (e.g. "</parameter>", "<invoke ...>")
    // at the start/end of <file> bodies. Those lines are never valid source, so strip them.
    private static final Pattern LEAKED_MARKUP_LINE = Pattern.compile(
            "^\\s*</?(parameter|invoke|function_calls|function_results|antml:[a-z_]+)\\b[^>]*>\\s*$",
            Pattern.CASE_INSENSITIVE
    );

    static String stripLeakedMarkup(String content) {
        List<String> lines = new ArrayList<>(List.of(content.split("\\R", -1)));
        while (!lines.isEmpty() && (lines.getFirst().isBlank() || LEAKED_MARKUP_LINE.matcher(lines.getFirst()).matches())) {
            lines.removeFirst();
        }
        while (!lines.isEmpty() && (lines.getLast().isBlank() || LEAKED_MARKUP_LINE.matcher(lines.getLast()).matches())) {
            lines.removeLast();
        }
        return String.join("\n", lines) + "\n";
    }

    public List<ChatEvent> parseChatEvents(String fullResponse, ChatMessage parentMessage) {
        List<ChatEvent> events = new ArrayList<>();
        int orderCounter = 1;

        Matcher matcher = GENERIC_TAG_PATTERN.matcher(fullResponse);

        while (matcher.find()) {
            String tagName = matcher.group(2).toLowerCase();
            String attributes = matcher.group(3);
            String content = matcher.group(4).trim();

            // Extract attributes map
            Map<String, String> attrMap = extractAttributes(attributes);

            ChatEvent.ChatEventBuilder builder = ChatEvent.builder()
                    .chatMessage(parentMessage)
                    .content(content) // This is your Markdown content
                    .sequenceOrder(orderCounter++);

            switch (tagName) {
                case "message" -> builder.type(ChatEventType.MESSAGE);
                case "file" -> {
                    builder.type(ChatEventType.FILE_EDIT);
                    builder.filePath(attrMap.get("path")); // Required for files
                    builder.content(stripLeakedMarkup(content));
//                    builder.content(null);
                }
                case "tool" -> {
                    builder.type(ChatEventType.TOOL_LOG);
                    builder.metadata(attrMap.get("args")); // Store raw file list in metadata
                }
                default -> { continue; }
            }

            events.add(builder.build());
        }

        return events;
    }

    private Map<String, String> extractAttributes(String attributeString) {
        Map<String, String> attributes = new HashMap<>();
        if (attributeString == null) return attributes;

        Matcher matcher = ATTRIBUTE_PATTERN.matcher(attributeString);
        while (matcher.find()) {
            attributes.put(matcher.group(1), matcher.group(2));
        }
        return attributes;
    }
}
