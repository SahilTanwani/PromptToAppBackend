package lovable_clone.service.impl;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import lovable_clone.dto.chat.StreamResponse;
import lovable_clone.entity.*;
import lovable_clone.enums.ChatEventType;
import lovable_clone.enums.MessageRole;
import lovable_clone.error.ResourceNotFoundException;
import lovable_clone.llm.LlmResponseParser;
import lovable_clone.llm.advisors.FileTreeContextAdvisor;
import lovable_clone.llm.PromptUtils;
import lovable_clone.llm.tools.CodeGenerationTools;
import lovable_clone.repository.*;
import lovable_clone.security.AuthUtil;
import lovable_clone.service.AiGenerationService;
import lovable_clone.service.ProjectFileService;
import lovable_clone.service.UsageService;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class AiGenerationServiceImpl implements AiGenerationService {
    private final ChatClient chatClient;
    private final AuthUtil authUtil;
    private final UsageService usageService;
    private final ChatSessionRepository chatSessionRepository;
    private final FileTreeContextAdvisor fileTreeContextAdvisor;
    private final ProjectFileService projectFileService;
    private final LlmResponseParser llmResponseParser;
    private final ProjectRepository projectRepository;
    private final UserRepository userRepository;
    private final ChatMessageRepository chatMessageRepository;
    private final ChatEventRepository chatEventRepository;
    private final UsageLogRepository usageLogRepository;

    private static final Pattern FILE_TAG_PATTERN = Pattern.compile("<file path=\"([^\"]+)\">(.*?)</file>", Pattern.DOTALL);



    @Override
    @PreAuthorize("@security.canEditProject(#projectId)")
    public Flux<StreamResponse> streamResponse(String userMessage, Long projectId) {

        usageService.checkDailyTokensUsage();

        Long userId = authUtil.getCurrentUserId();
        ChatSession chatSession = createChatSessionIfNotExists(projectId, userId);

        // 1. Capture the security context from the main Spring Web thread
        org.springframework.security.core.context.SecurityContext securityContext =
                org.springframework.security.core.context.SecurityContextHolder.getContext();

        GenerationRun run = new GenerationRun(userMessage, projectId,
                Map.of("userId", userId, "projectId", projectId),
                new CodeGenerationTools(projectFileService, projectId));

        return attempt(run, 0)
                // Explicit end-of-reply signal: lets the UI tell "finished" apart from "connection died"
                .concatWith(Flux.just(new StreamResponse(DONE_MARKER)))
                .doOnComplete(() -> Schedulers.boundedElastic().schedule(() -> {
                    // 2. Set the context on the background thread before executing secured methods
                    org.springframework.security.core.context.SecurityContextHolder.setContext(securityContext);
                    try {
                        long firstChunk = run.firstChunkAt.get() == 0 ? System.currentTimeMillis() : run.firstChunkAt.get();
                        long duration = (firstChunk - run.startedAt) / 1000;
                        finalizeChats(userMessage, chatSession, run.buffer.toString(), duration,
                                run.promptTokens.get(), run.completionTokens.get(), run.totalTokens.get());
                    } finally {
                        // 3. Always clean up the context to prevent memory leaks in thread pools
                        org.springframework.security.core.context.SecurityContextHolder.clearContext();
                    }
                }));
    }

    // ---------------------------------------------------------------------------------------------
    // Resumable generation: if the model stream ends without a normal STOP (provider dropped the
    // connection, errored mid-stream, or hit max-tokens) we transparently continue the same answer.
    // ---------------------------------------------------------------------------------------------

    // The model fairly often ends its turn early (e.g. right after a tool call); each resume is cheap
    private static final int MAX_RESUMES = 4;
    private static final Pattern COMPLETED_MESSAGE = Pattern.compile("<message[^>]*phase=\"completed\"[^>]*>[\\s\\S]*?</message>");
    private static final int MALFORMED_MIN_CHARS = 3000;

    /** Test switch (default off): cut the FIRST attempt after this many characters to exercise resume. */
    @org.springframework.beans.factory.annotation.Value("${ai.debug.simulate-drop-after-chars:0}")
    private int simulateDropAfterChars;
    /** Sent to the client before a resumed attempt: tells the UI to drop any half-written file. */
    static final String RESUME_MARKER = "<!--resume-->";
    /** Always the last event of a reply. If the client never sees it, the stream was cut off. */
    static final String DONE_MARKER = "<!--done-->";

    private static final String INCOMPLETE_NOTICE = "\n<message phase=\"incomplete\">⚠️ **I couldn't finish this response** - the AI model "
            + "kept stopping before it was done. Files marked as edited above were saved. Click **Continue** (or send \"continue\") and I'll pick up where I left off.</message>";

    /** Mutable state shared by all attempts of one user request. */
    private static final class GenerationRun {
        final String userMessage;
        final Long projectId;
        final Map<String, Object> advisorParams;
        final CodeGenerationTools tools;
        final StringBuilder buffer = new StringBuilder();
        final long startedAt = System.currentTimeMillis();
        final AtomicLong firstChunkAt = new AtomicLong(0);
        final AtomicInteger promptTokens = new AtomicInteger();
        final AtomicInteger completionTokens = new AtomicInteger();
        final AtomicInteger totalTokens = new AtomicInteger();
        volatile boolean lastAttemptMalformed;

        GenerationRun(String userMessage, Long projectId, Map<String, Object> advisorParams, CodeGenerationTools tools) {
            this.userMessage = userMessage;
            this.projectId = projectId;
            this.advisorParams = advisorParams;
            this.tools = tools;
        }
    }

    private Flux<StreamResponse> attempt(GenerationRun run, int attemptNo) {
        AtomicReference<String> lastFinishReason = new AtomicReference<>();
        AtomicReference<Usage> attemptUsage = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();

        ChatClient.ChatClientRequestSpec spec = chatClient.prompt()
                .system(PromptUtils.CODE_GENERATION_SYSTEM_PROMPT);
        if (attemptNo == 0) {
            spec = spec.user(run.userMessage);
        } else {
            String soFar = run.buffer.toString();
            spec = spec.messages(
                    new UserMessage(run.userMessage),
                    new AssistantMessage(soFar.isBlank() ? "(no output yet)" : soFar),
                    new UserMessage(run.lastAttemptMalformed ? MALFORMED_PROMPT : continuationPrompt(soFar)));
        }

        Flux<StreamResponse> stream = spec
                .tools(run.tools)
                .advisors(advisorSpec -> {
                    advisorSpec.params(run.advisorParams);
                    advisorSpec.advisors(fileTreeContextAdvisor);
                })
                .stream()
                .chatResponse()
                .doOnNext(response -> {
                    if (response.getMetadata() != null && response.getMetadata().getUsage() != null) {
                        attemptUsage.set(response.getMetadata().getUsage());
                    }
                    if (response.getResult() == null) return;
                    var meta = response.getResult().getMetadata();
                    if (meta != null && meta.getFinishReason() != null && !meta.getFinishReason().isBlank()) {
                        lastFinishReason.set(meta.getFinishReason());
                    }
                    String text = response.getResult().getOutput().getText();
                    if (text != null && !text.isEmpty()) {
                        run.firstChunkAt.compareAndSet(0, System.currentTimeMillis());
                        run.buffer.append(text);
                    }
                    if (attemptNo == 0 && simulateDropAfterChars > 0 && run.buffer.length() > simulateDropAfterChars) {
                        throw new IllegalStateException("Simulated model connection drop (ai.debug.simulate-drop-after-chars)");
                    }
                })
                .filter(response -> response.getResult() != null)
                .map(response -> {
                    String text = response.getResult().getOutput().getText();
                    return new StreamResponse(text != null ? text : "");
                })
                // A provider error mid-stream is treated like a dropped connection: resume below
                .onErrorResume(error -> {
                    log.warn("Model stream failed for projectId {} (attempt {}): {}", run.projectId, attemptNo + 1, error.toString());
                    failure.set(error);
                    return Flux.empty();
                });

        return stream.concatWith(Flux.defer(() -> {
            addUsage(run, attemptUsage.get());
            String reason = lastFinishReason.get();
            String output = run.buffer.toString();
            // Every reply must end with its <message phase="completed">. Without it the model stopped
            // early - e.g. it sometimes returns an empty turn (finishReason STOP) right after a tool call.
            boolean hasCompletedMessage = COMPLETED_MESSAGE.matcher(output).find();
            // A long reply that "completed" but wrote zero <file> blocks used the wrong output format.
            boolean malformed = hasCompletedMessage && !output.contains("</file>") && output.length() > MALFORMED_MIN_CHARS;
            boolean finishedNormally = failure.get() == null && hasCompletedMessage && !malformed;
            if (finishedNormally) {
                return Flux.empty();
            }

            log.warn("Model reply for projectId {} incomplete (attempt {}, finishReason={}, error={}, completedMsg={}, malformed={})",
                    run.projectId, attemptNo + 1, reason, failure.get() != null, hasCompletedMessage, malformed);
            run.lastAttemptMalformed = malformed;

            // Drop a half-written file / close a half-written message so the output stays well-formed
            String cleaned = closeOpenTags(run.buffer.toString());
            run.buffer.setLength(0);
            run.buffer.append(cleaned);

            if (attemptNo >= MAX_RESUMES) {
                run.buffer.append(INCOMPLETE_NOTICE);
                return Flux.just(new StreamResponse(RESUME_MARKER), new StreamResponse(INCOMPLETE_NOTICE));
            }
            return Flux.just(new StreamResponse(RESUME_MARKER)).concatWith(attempt(run, attemptNo + 1));
        }));
    }

    private static void addUsage(GenerationRun run, Usage usage) {
        if (usage == null) return;
        if (usage.getPromptTokens() != null) run.promptTokens.addAndGet(usage.getPromptTokens());
        if (usage.getCompletionTokens() != null) run.completionTokens.addAndGet(usage.getCompletionTokens());
        if (usage.getTotalTokens() != null) run.totalTokens.addAndGet(usage.getTotalTokens());
    }

    /** Remove an unterminated trailing <file> and close an unterminated <message>/<tool>. */
    static String closeOpenTags(String text) {
        int openFile = text.lastIndexOf("<file");
        if (openFile > text.lastIndexOf("</file>")) {
            text = text.substring(0, openFile);
        }
        if (text.lastIndexOf("<message") > text.lastIndexOf("</message>")) {
            text = text + "</message>";
        }
        if (text.lastIndexOf("<tool") > text.lastIndexOf("</tool>")) {
            text = text + "</tool>";
        }
        return text;
    }

    private static final String MALFORMED_PROMPT = "SYSTEM NOTICE: your previous reply did not use the required output format, "
            + "so NO files were saved. Output every file you planned again, each as <file path=\"src/...\">full file content</file> "
            + "(no other tags, no markdown fences), dependencies first and src/App.tsx last, then the completed <message>. "
            + "Do not repeat your plan or explanations.";

    private static String continuationPrompt(String soFar) {
        java.util.LinkedHashSet<String> done = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = FILE_TAG_PATTERN.matcher(soFar);
        while (m.find()) done.add(m.group(1));
        return "SYSTEM NOTICE: your previous response stopped before you finished (it ended without the completed <message>). "
                + "Continue EXACTLY where you left off - this is the same response, so do not greet, re-plan or repeat earlier messages. "
                + (done.isEmpty() ? "No files were completed yet. "
                    : "These files are already complete and saved, do NOT output them again: " + String.join(", ", done) + ". ")
                + "If you were in the middle of a file, output that whole file again from the start. "
                + "Then output the remaining planned files (dependencies first, src/App.tsx last) and finish with the completed <message>.";
    }

    private void finalizeChats(String userMessage, ChatSession chatSession, String fullText, Long duration,
                               int promptTokens, int completionTokens, int totalTokens) {
        Long projectId = chatSession.getProject().getId();

        if(totalTokens > 0) {
            usageService.recordTokenUsage(chatSession.getUser().getId(), totalTokens);
        }

        // Save the User message (Using the safe promptTokens variable)
        chatMessageRepository.save(
                ChatMessage.builder()
                        .chatSession(chatSession)
                        .role(MessageRole.USER)
                        .content(userMessage)
                        .tokensUsed(promptTokens) // ✅ SAFE
                        .build()
        );

        ChatMessage assistantChatMessage = ChatMessage.builder()
                .role(MessageRole.ASSISTANT)
                .content("Assistant Message here...")
                .chatSession(chatSession)
                .tokensUsed(completionTokens) // ✅ SAFE
                .build();

        assistantChatMessage = chatMessageRepository.save(assistantChatMessage);

        List<ChatEvent> chatEventList = llmResponseParser.parseChatEvents(fullText, assistantChatMessage);
        chatEventList.addFirst(ChatEvent.builder()
                .type(ChatEventType.THOUGHT)
                .chatMessage(assistantChatMessage)
                .content("Thought for " + duration + "s")
                .sequenceOrder(0)
                .build());

        chatEventList.stream()
                .filter(e -> e.getType() == ChatEventType.FILE_EDIT)
                .forEach(e -> projectFileService.saveFile(projectId, e.getFilePath(), e.getContent()));

        chatEventRepository.saveAll(chatEventList);
    }

    private ChatSession createChatSessionIfNotExists(Long projectId, Long userId) {
        ChatSessionId chatSessionId = new ChatSessionId(projectId, userId);
        ChatSession chatSession = chatSessionRepository.findById(chatSessionId).orElse(null);

        if(chatSession == null) {
            Project project = projectRepository.findById(projectId)
                    .orElseThrow(() -> new ResourceNotFoundException("Project", projectId.toString()));
            User user = userRepository.findById(userId)
                    .orElseThrow(() -> new ResourceNotFoundException("User", userId.toString()));

            chatSession = ChatSession.builder()
                    .id(chatSessionId)
                    .project(project)
                    .user(user)
                    .build();

            chatSession = chatSessionRepository.save(chatSession);
        }
        return chatSession;
//        return null;
    }
}
