package dev.langchain4j.cdi.agenticai.llm;

import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.cdi.agenticai.LlmSettings;
import dev.langchain4j.cdi.aiservice.AiServiceSettings;
import dev.langchain4j.cdi.aiservice.CdiLookupHelper;
import dev.langchain4j.cdi.aiservice.CommonAIServiceCreator;
import dev.langchain4j.cdi.core.config.spi.LLMConfigProvider;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.memory.ChatMemory;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.rag.RetrievalAugmentor;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.V;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import jakarta.ai.agent.LLMException;
import jakarta.ai.agent.LargeLanguageModel;
import jakarta.enterprise.inject.Instance;
import jakarta.json.bind.Jsonb;
import jakarta.json.bind.JsonbBuilder;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The {@link LargeLanguageModel} of this implementation: it sends the prompts to a LangChain4j {@link ChatModel} bean.
 *
 * <p>The chat model is the default {@code ChatModel} bean of the application, or the one named by the configuration
 * property {@value #CHAT_MODEL_NAME_PROPERTY}. It is looked up at the first query.
 *
 * <p>An agent annotated with {@link LlmSettings} has its own: its chat model, system message, tools, retrieval and
 * guardrails apply to the queries of its workflows.
 *
 * <p>Inside a workflow the queries are one conversation: the model is sent the earlier prompts of the workflow and its
 * answers to them, up to the last {@value #CONVERSATION_WINDOW} messages, or as many as the configuration property
 * {@value #CONVERSATION_MAX_MESSAGES_PROPERTY} says. A query that a tool makes while another query of the workflow is
 * in progress is not part of it. A query that fails leaves no trace in the conversation. The conversation ends with the
 * workflow. Outside a workflow each query stands alone, and so does a query made on another thread than the one the
 * workflow runs on.
 *
 * <p>A prompt is sent as it is, once its {@code {}} placeholders are replaced. A result of another type than
 * {@code String} is read from the answer with Jakarta JSON Binding: the prompt has to ask the model for JSON, nothing
 * is added to it.
 *
 * <p>The CDI extensions register it as a bean only when the application does not provide a {@link LargeLanguageModel}
 * of its own.
 */
public final class LangChain4jLargeLanguageModel implements LargeLanguageModel, AutoCloseable {

    /** The name of the bean the build-compatible extension registers: a bean that is only looked up needs one. */
    public static final String BEAN_NAME = "dev.langchain4j.cdi.agenticai.LargeLanguageModel";

    /**
     * The configuration property that names the {@code ChatModel} bean to use, read through the {@code LLMConfig} of
     * langchain4j-cdi. Without it the default {@code ChatModel} bean is used.
     */
    public static final String CHAT_MODEL_NAME_PROPERTY = "dev.langchain4j.cdi.agentic-ai.chat-model-name";

    /**
     * The configuration property that says how many messages of a workflow the model is sent again at most, read
     * through the {@code LLMConfig} of langchain4j-cdi.
     */
    public static final String CONVERSATION_MAX_MESSAGES_PROPERTY =
            "dev.langchain4j.cdi.agentic-ai.conversation-max-messages";

    /** How many messages of a workflow the model is sent again: more than a workflow is expected to exchange. */
    static final int CONVERSATION_WINDOW = 100;

    /** A prompt, a request for a tool, its result and the answer: less would cut a query in two. */
    static final int MIN_CONVERSATION_WINDOW = 4;

    private static final Logger LOGGER = Logger.getLogger(LangChain4jLargeLanguageModel.class.getName());
    private static final String DEFAULT_BEAN = "#default";
    /** A query that is part of the conversation of a workflow. The prompt is one variable: it is not a template. */
    interface Conversation extends ChatMemoryAccess {
        @UserMessage("{{it}}")
        String chat(@MemoryId Object runId, @V("it") String prompt);
    }

    /** A query that stands alone. */
    interface SingleQuery {
        @UserMessage("{{it}}")
        String chat(@V("it") String prompt);
    }

    /**
     * What queries go through, built once the chat model is known.
     *
     * @param single for the queries that stand alone; only the services without {@link LlmSettings} have it
     */
    private record Services(ChatModel model, Conversation conversation, SingleQuery single) {}

    private final Instance<Object> lookup;
    private final boolean quarkus;
    private final ConversationSource conversations;
    private final Object lock = new Object();
    private final Supplier<ChatMemory> memory = this::newConversation;
    /** The workflows that have a query in progress on the current thread. */
    private final ThreadLocal<Set<Object>> queryInProgress = new ThreadLocal<>();
    /** For the agents that have {@link LlmSettings}. */
    private final Map<Class<?>, Services> agentServices = new ConcurrentHashMap<>();

    private final Map<Class<?>, Object> agentLocks = new ConcurrentHashMap<>();

    private volatile Services services;
    private volatile int conversationWindow;
    private volatile Jsonb jsonb;
    private boolean ownJsonb;
    private boolean closed;

    /**
     * @param lookup resolves the chat model and the other beans the queries use
     * @param conversations gives the conversation of the workflow in progress
     */
    public LangChain4jLargeLanguageModel(Instance<Object> lookup, ConversationSource conversations) {
        // The container of the application first: the lookup of an extension does not see every bean on some servers
        this.lookup = ApplicationLookup.of(Objects.requireNonNull(lookup, "lookup"));
        this.quarkus = lookup.getClass().getName().startsWith("io.quarkus.");
        this.conversations = Objects.requireNonNull(conversations, "conversations");
    }

    @Override
    public String query(String prompt) {
        return ask(PromptRenderer.render(prompt, null, null));
    }

    @Override
    public String query(String prompt, Object... parameters) {
        return ask(render(prompt, parameters));
    }

    @Override
    public <T> T query(String prompt, Class<T> resultType) {
        requireResultType(resultType);
        return convert(ask(PromptRenderer.render(prompt, null, null)), resultType);
    }

    @Override
    public <T> T query(String prompt, Class<T> resultType, Object... parameters) {
        requireResultType(resultType);
        return convert(ask(render(prompt, parameters)), resultType);
    }

    /**
     * {@inheritDoc}
     *
     * <p>Gives this object for a type it is of, {@code Object} included, and the LangChain4j {@link ChatModel} the
     * queries are sent to for a type the chat model is of.
     */
    @Override
    public <T> T unwrap(Class<T> implClass) {
        if (implClass == null) {
            throw new IllegalArgumentException("The type to unwrap to is null");
        }
        if (implClass.isInstance(this)) {
            return implClass.cast(this);
        }
        ChatModel model = implClass.isAssignableFrom(ChatModel.class) || ChatModel.class.isAssignableFrom(implClass)
                ? currentServices().model()
                : null;
        if (implClass.isInstance(model)) {
            return implClass.cast(model);
        }
        throw new IllegalArgumentException("This LargeLanguageModel cannot be unwrapped to " + implClass.getName()
                + ": it gives itself and the LangChain4j ChatModel it uses");
    }

    /**
     * This model as the instance of a bean of a normal scope, which the container hands out behind a client proxy.
     *
     * <p>A container may answer a call that returns the bean instance itself with the proxy instead (Weld does):
     * {@code unwrap(LangChain4jLargeLanguageModel.class)} would then fail with a {@code ClassCastException} in the
     * caller. The object returned here forwards every call to this model, so that what {@code unwrap} returns is never
     * the bean instance.
     *
     * @return the object to give the container as the bean instance
     */
    public LargeLanguageModel asBeanInstance() {
        return new BeanInstance(this);
    }

    private record BeanInstance(LangChain4jLargeLanguageModel model) implements LargeLanguageModel {

        @Override
        public String query(String prompt) {
            return model.query(prompt);
        }

        @Override
        public <T> T query(String prompt, Class<T> resultType) {
            return model.query(prompt, resultType);
        }

        @Override
        public String query(String prompt, Object... parameters) {
            return model.query(prompt, parameters);
        }

        @Override
        public <T> T query(String prompt, Class<T> resultType, Object... parameters) {
            return model.query(prompt, resultType, parameters);
        }

        @Override
        public <T> T unwrap(Class<T> implClass) {
            return model.unwrap(implClass);
        }
    }

    /**
     * Releases what this model holds. The CDI extensions call it when the bean is destroyed; a query made afterwards
     * fails with an {@code IllegalStateException}.
     */
    @Override
    public void close() {
        synchronized (lock) {
            if (ownJsonb && jsonb != null) {
                try {
                    jsonb.close();
                } catch (Exception e) {
                    LOGGER.log(Level.FINE, "The JSON-B instance of the LargeLanguageModel could not be closed", e);
                }
            }
            jsonb = null;
            services = null;
            closed = true;
            agentServices.clear();
        }
    }

    private static void requireResultType(Class<?> resultType) {
        if (resultType == null) {
            throw new IllegalArgumentException("The type of the result is null");
        }
    }

    private String render(String prompt, Object[] parameters) {
        // JSON-B is only needed for the parameters that are neither text nor null
        boolean structured = false;
        if (parameters != null) {
            for (Object parameter : parameters) {
                structured |= parameter != null && !(parameter instanceof CharSequence);
            }
        }
        return PromptRenderer.render(prompt, parameters, structured ? jsonb() : null);
    }

    private String ask(String prompt) {
        if (prompt.isBlank()) {
            throw new IllegalArgumentException(
                    "The prompt is blank once its parameters are in place: there is nothing to send to the model");
        }
        Object runId = conversations.runId().orElse(null);
        Set<Object> inProgress = queryInProgress.get();
        if (runId == null || (inProgress != null && inProgress.contains(runId))) {
            // Outside a workflow, or asked by a tool while the model waits for it: the query stands alone
            SingleQuery single = services().single();
            try {
                return single.chat(prompt);
            } catch (RuntimeException e) {
                throw failed(e);
            }
        }
        Services current = currentServices();
        ChatMemory conversation = conversations.chatMemory(memory).orElse(null);
        List<ChatMessage> before = conversation == null ? List.of() : List.copyOf(conversation.messages());
        if (inProgress == null) {
            inProgress = new HashSet<>();
            queryInProgress.set(inProgress);
        }
        inProgress.add(runId);
        try {
            return current.conversation().chat(runId, prompt);
        } catch (RuntimeException e) {
            if (conversation != null) {
                // The prompt that got no answer is not part of the conversation: the workflow may well go on
                conversation.clear();
                before.forEach(conversation::add);
            }
            throw failed(e);
        } finally {
            inProgress.remove(runId);
            if (inProgress.isEmpty()) {
                queryInProgress.remove();
            }
            // The workflow run holds the conversation: the AI service is not to keep it after the run
            current.conversation().evictChatMemory(runId);
        }
    }

    /** @return the failure of a query as the specification wants it; the one of a query made meanwhile as it is */
    private static LLMException failed(RuntimeException e) {
        return e instanceof LLMException llmException
                ? llmException
                : new LLMException("The query to the model failed: " + e.getMessage(), e);
    }

    private <T> T convert(String answer, Class<T> resultType) {
        if (resultType == String.class || resultType == Object.class || resultType == CharSequence.class) {
            return resultType.cast(answer);
        }
        @SuppressWarnings("unchecked")
        Class<T> boxed = (Class<T>) MethodType.methodType(resultType).wrap().returnType();
        if (answer == null) {
            throw new LLMException("The model gave no text to read a " + resultType.getName() + " from");
        }
        String json = withoutCodeFence(answer);
        try {
            if (boxed.isEnum()) {
                return enumConstant(boxed, json);
            }
            if (boxed == Integer.class || boxed == Long.class || boxed == Short.class || boxed == Byte.class) {
                return boxed.cast(wholeNumber(boxed, json));
            }
            T result = jsonb().fromJson(json, boxed);
            if (result == null) {
                throw new LLMException("The answer of the model holds no " + resultType.getName() + ": " + answer);
            }
            return result;
        } catch (LLMException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new LLMException(
                    "The answer of the model cannot be read as " + resultType.getName() + ": " + answer, e);
        }
    }

    /** Models often wrap JSON in a Markdown code block. */
    private static String withoutCodeFence(String answer) {
        String text = answer.strip();
        if (text.startsWith("```") && text.endsWith("```") && text.length() >= 6) {
            int firstLine = text.indexOf('\n');
            if (firstLine > 0 && firstLine < text.length() - 3) {
                return text.substring(firstLine + 1, text.length() - 3).strip();
            }
        }
        return text;
    }

    /** JSON Binding wraps a number that does not fit its type around, without a word: read it exactly instead. */
    private static Number wholeNumber(Class<?> type, String json) {
        BigDecimal number = new BigDecimal(json);
        if (type == Integer.class) {
            return number.intValueExact();
        }
        if (type == Long.class) {
            return number.longValueExact();
        }
        return type == Short.class ? (Number) number.shortValueExact() : (Number) number.byteValueExact();
    }

    private static <T> T enumConstant(Class<T> enumType, String text) {
        String name = text.length() >= 2 && text.startsWith("\"") && text.endsWith("\"")
                ? text.substring(1, text.length() - 1)
                : text;
        for (T constant : enumType.getEnumConstants()) {
            if (((Enum<?>) constant).name().equals(name)) {
                return constant;
            }
        }
        for (T constant : enumType.getEnumConstants()) {
            if (((Enum<?>) constant).name().equalsIgnoreCase(name.strip())) {
                return constant;
            }
        }
        throw new LLMException("The answer of the model is not a constant of " + enumType.getName() + ": " + text);
    }

    private Jsonb jsonb() {
        Jsonb current = jsonb;
        if (current == null) {
            synchronized (lock) {
                current = jsonb;
                if (current == null) {
                    // The Jsonb of the application, when it has made one a bean, with its configuration
                    Instance<Jsonb> bean = lookup.select(Jsonb.class);
                    ownJsonb = !bean.isResolvable();
                    current = ownJsonb ? JsonbBuilder.create() : bean.get();
                    jsonb = current;
                }
            }
        }
        return current;
    }

    /** @return what the query in progress goes through: the services of the running agent when it has settings */
    private Services currentServices() {
        Class<?> agentClass = conversations.agentClass().orElse(null);
        LlmSettings settings = agentClass == null ? null : agentClass.getAnnotation(LlmSettings.class);
        if (settings == null) {
            return services();
        }
        Services current = agentServices.get(agentClass);
        if (current == null) {
            // One build for each agent: what it resolves (tools, guardrails) is created once. Not inside the map: a
            // tool may itself query the model while it is created
            synchronized (agentLocks.computeIfAbsent(agentClass, key -> new Object())) {
                current = agentServices.get(agentClass);
                if (current == null) {
                    current = agentServices(agentClass, settings);
                    synchronized (lock) {
                        // Not after close(), which emptied the map
                        requireOpen();
                        Services earlier = agentServices.putIfAbsent(agentClass, current);
                        current = earlier != null ? earlier : current;
                    }
                }
            }
        }
        return current;
    }

    /** @return the services of the agents without settings, and of the queries that stand alone */
    private Services services() {
        Services current = services;
        if (current == null) {
            synchronized (lock) {
                current = services;
                if (current == null) {
                    requireOpen();
                    ChatModel model = chatModel(
                            configuredChatModelName(), "the configuration property " + CHAT_MODEL_NAME_PROPERTY);
                    Conversation conversation = AiServices.builder(Conversation.class)
                            .chatModel(model)
                            .chatMemoryProvider(
                                    runId -> conversations.chatMemory(memory).orElseGet(memory))
                            .build();
                    SingleQuery single = AiServices.builder(SingleQuery.class)
                            .chatModel(model)
                            .build();
                    current = new Services(model, conversation, single);
                    services = current;
                }
            }
        }
        return current;
    }

    private void requireOpen() {
        synchronized (lock) {
            if (closed) {
                throw new IllegalStateException("This LargeLanguageModel is closed: its bean was destroyed");
            }
        }
    }

    private Services agentServices(Class<?> agentClass, LlmSettings settings) {
        requireOpen();
        String owner = agentClass.getSimpleName();
        ChatModel model = CdiLookupHelper.hasText(settings.chatModelName())
                ? chatModel(settings.chatModelName(), "@LlmSettings of " + agentClass.getName())
                : services().model();
        try {
            AiServices<Conversation> builder = AiServices.builder(Conversation.class)
                    .chatModel(model)
                    // The conversation keeps each prompt as it was sent: with what retrieval added to it, and as the
                    // input guardrails rewrote it. Keeping the prompt as written would undo what a guardrail redacted.
                    .chatMemoryProvider(
                            runId -> conversations.chatMemory(memory).orElseGet(memory));
            String systemMessage = CdiLookupHelper.resolveExpression(settings.systemMessage());
            if (CdiLookupHelper.hasText(systemMessage)) {
                builder.systemMessage(systemMessage);
            }
            List<Object> tools = new ArrayList<>(CdiLookupHelper.resolveToolInstances(settings.tools(), lookup));
            tools.addAll(CdiLookupHelper.resolveToolsByName(settings.toolNames(), lookup));
            AiServiceSettings.builder(lookup, owner)
                    .toolProviderNames(settings.toolProviderNames())
                    .tools(tools)
                    .toolArgumentsErrorHandlerName(settings.toolArgumentsErrorHandlerName())
                    .toolExecutionErrorHandlerName(settings.toolExecutionErrorHandlerName())
                    .toolSearchStrategyName(settings.toolSearchStrategyName())
                    .hallucinatedToolNameStrategyName(settings.hallucinatedToolNameStrategyName())
                    .inputGuardrailsConfigName(settings.inputGuardrailsConfigName())
                    .outputGuardrailsConfigName(settings.outputGuardrailsConfigName())
                    .toolInputGuardrails(settings.toolInputGuardrails())
                    .toolInputGuardrailNames(settings.toolInputGuardrailNames())
                    .toolOutputGuardrails(settings.toolOutputGuardrails())
                    .toolOutputGuardrailNames(settings.toolOutputGuardrailNames())
                    .toolInputGuardrailsConfigName(settings.toolInputGuardrailsConfigName())
                    .toolOutputGuardrailsConfigName(settings.toolOutputGuardrailsConfigName())
                    .systemMessageTransformerName(settings.systemMessageTransformerName())
                    .maxToolCallingRoundTrips(settings.maxToolCallingRoundTrips())
                    .executeToolsConcurrently(settings.executeToolsConcurrently())
                    .toolExecutorName(settings.toolExecutorName())
                    .resolve()
                    .applyTo(builder);
            requireBean(ContentRetriever.class, settings.contentRetrieverName(), "contentRetrieverName");
            requireBean(RetrievalAugmentor.class, settings.retrievalAugmentorName(), "retrievalAugmentorName");
            CommonAIServiceCreator.applyRetrieval(
                    builder, lookup, settings.contentRetrieverName(), settings.retrievalAugmentorName());
            CommonAIServiceCreator.applyGuardrails(
                    builder,
                    lookup,
                    settings.inputGuardrails(),
                    settings.inputGuardrailNames(),
                    settings.outputGuardrails(),
                    settings.outputGuardrailNames(),
                    owner);
            CommonAIServiceCreator.registerNamedListeners(builder, lookup, settings.listenerNames(), owner);
            return new Services(model, builder.build(), null);
        } catch (RuntimeException e) {
            throw new LLMException(
                    "The LargeLanguageModel of agent " + agentClass.getName()
                            + " cannot be set up from its @LlmSettings: " + e.getMessage(),
                    e);
        }
    }

    /** A retrieval that is named and missing is not left out without a word: the agent would answer without it. */
    private void requireBean(Class<?> type, String name, String attribute) {
        if (!CdiLookupHelper.hasText(name)) {
            return;
        }
        Instance<?> bean = CdiLookupHelper.getInstance(lookup, type, name);
        if (bean == null || !bean.isResolvable()) {
            throw new IllegalStateException(
                    "no " + type.getSimpleName() + " bean is named \"" + name + "\", the value of " + attribute);
        }
    }

    /**
     * What makes the {@link LlmSettings} of an agent unusable, as far as the annotation alone tells: for the CDI
     * extensions to report when the application is deployed rather than at the first query of the agent.
     *
     * @param agentClass the class of an agent
     * @return the problems, empty when there is none or when the class has no settings
     */
    public static List<String> settingsProblems(Class<?> agentClass) {
        LlmSettings settings = agentClass.getAnnotation(LlmSettings.class);
        List<String> problems = new ArrayList<>();
        if (settings == null) {
            return problems;
        }
        String where = "@LlmSettings of " + agentClass.getName();
        if (settings.maxToolCallingRoundTrips() != -1 && settings.maxToolCallingRoundTrips() < 1) {
            problems.add(where + " has maxToolCallingRoundTrips = " + settings.maxToolCallingRoundTrips()
                    + ": it is to be positive, or -1 for the default");
        }
        if (settings.systemMessage().contains("{{")) {
            problems.add(where + " has a systemMessage with \"{{\", which LangChain4j reads as the start of a template"
                    + " variable: the system message of an agent is plain text");
        }
        for (Class<?> tool : settings.tools()) {
            if (tool.isInterface() || Modifier.isAbstract(tool.getModifiers())) {
                problems.add(where + " names the tool class " + tool.getName()
                        + ", an interface or an abstract class: a tool class is a bean class, or has a constructor"
                        + " without parameters");
            } else if (!hasToolMethod(tool)) {
                problems.add(where + " names the tool class " + tool.getName()
                        + ", which has no method annotated with @Tool");
            }
        }
        return problems;
    }

    private static boolean hasToolMethod(Class<?> toolClass) {
        for (Class<?> type = toolClass; type != null && type != Object.class; type = type.getSuperclass()) {
            for (Method method : type.getDeclaredMethods()) {
                if (method.isAnnotationPresent(Tool.class)) {
                    return true;
                }
            }
        }
        return false;
    }

    private ChatMemory newConversation() {
        int window = conversationWindow;
        if (window == 0) {
            window = configuredConversationWindow();
            conversationWindow = window;
        }
        // A system message that changes from one query to the next replaces the earlier one, at the head
        return MessageWindowChatMemory.builder()
                .maxMessages(window)
                .alwaysKeepSystemMessageFirst(true)
                .build();
    }

    private static int configuredConversationWindow() {
        String value;
        try {
            value = LLMConfigProvider.getLlmConfig().getValue(CONVERSATION_MAX_MESSAGES_PROPERTY);
        } catch (RuntimeException | LinkageError e) {
            return CONVERSATION_WINDOW;
        }
        if (!CdiLookupHelper.hasText(value)) {
            return CONVERSATION_WINDOW;
        }
        try {
            int window = Integer.parseInt(value.strip());
            if (window >= MIN_CONVERSATION_WINDOW) {
                return window;
            }
        } catch (NumberFormatException e) {
            // Reported below
        }
        LOGGER.log(
                Level.WARNING,
                "{0} = {1} is not a number of messages, at least {3}: the conversations keep {2} messages",
                new Object[] {CONVERSATION_MAX_MESSAGES_PROPERTY, value, CONVERSATION_WINDOW, MIN_CONVERSATION_WINDOW});
        return CONVERSATION_WINDOW;
    }

    /**
     * @param name the name of the bean, or {@code "#default"}
     * @param source where the name comes from, for the message when no such bean exists
     */
    private ChatModel chatModel(String name, String source) {
        ChatModel model;
        try {
            model = CdiLookupHelper.resolveSingle(lookup, ChatModel.class, name);
        } catch (RuntimeException e) {
            throw new LLMException("The ChatModel bean of the LargeLanguageModel cannot be created", e);
        }
        if (model == null) {
            throw new LLMException(
                    DEFAULT_BEAN.equals(name)
                            ? "The LargeLanguageModel needs a LangChain4j ChatModel and the application has no default"
                                    + " ChatModel bean, or several: declare one, or name the one to use with the"
                                    + " configuration property " + CHAT_MODEL_NAME_PROPERTY + removedBeanHint()
                            : "The application has no ChatModel bean named \"" + name + "\", the name given by "
                                    + source);
        }
        return model;
    }

    /** Quarkus removes the beans nothing injects when the application is built, and the model is looked up. */
    private String removedBeanHint() {
        return quarkus
                ? ". On Quarkus, a ChatModel bean that nothing injects is removed when the application is built:"
                        + " annotate it with @Unremovable, or give it a bean name and name it with that property"
                : "";
    }

    private static String configuredChatModelName() {
        try {
            String name = LLMConfigProvider.getLlmConfig().getValue(CHAT_MODEL_NAME_PROPERTY);
            return CdiLookupHelper.hasText(name) ? name.strip() : DEFAULT_BEAN;
        } catch (RuntimeException | LinkageError e) {
            // No langchain4j-cdi configuration in this application
            LOGGER.log(Level.FINE, "No LLMConfig to read " + CHAT_MODEL_NAME_PROPERTY + " from", e);
            return DEFAULT_BEAN;
        }
    }
}
