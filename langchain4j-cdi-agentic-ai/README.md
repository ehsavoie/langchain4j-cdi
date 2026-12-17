# LangChain4j CDI: Jakarta Agentic AI

An implementation of [Jakarta Agentic AI](https://jakarta.ee/specifications/agentic-ai/1.0/) 1.0.0-M1 on top of LangChain4j CDI: agents are CDI bean classes annotated with `jakarta.ai.agent.Agent`, and their `jakarta.ai.agent.LargeLanguageModel` sends its prompts to a LangChain4j `ChatModel` bean.

The usage guide is [docs/content/jakarta-agentic-ai.md](../docs/content/jakarta-agentic-ai.md).

## Modules

| Module | Content |
|---|---|
| `langchain4j-cdi-agentic-ai-runtime` | The workflow engine, the `@WorkflowScoped` context, the `LargeLanguageModel`, and what the application may use beyond the specification: `AgentRunner`, `@LlmSettings`, `@SubAgent` |
| `langchain4j-cdi-agentic-ai-portable-ext` | The portable CDI extension: WildFly, GlassFish, Liberty, Weld |
| `langchain4j-cdi-agentic-ai-build-compatible-ext` | The build-compatible extension for Quarkus and Helidon |
| `langchain4j-cdi-agentic-ai-tck` | Runs the TCK of the specification. Not published |

## Status

- The 1.0.0-M1 TCK passes on Weld (embedded) and on WildFly 38: 181 tests run, none fails, and the 24 skipped are the checks the TCK makes when no implementation is present.
- The build-compatible extension passes the same TCK on Weld and on WildFly (`-Dtck.implementation=langchain4j-cdi-agentic-ai-build-compatible-ext`), and has integration tests on Quarkus and Helidon (`langchain4j-cdi-integration-tests`). The TCK is not run on Quarkus or Helidon themselves.
- The M1 TCK ships its own `LargeLanguageModel` stub in every test archive, so it does not exercise the `LargeLanguageModel` of this implementation: the tests of the runtime and of the portable extension do.
- The specification is a draft. Upstream already renames `@HandleException` to `@OnException` and makes `@Agent` a stereotype; this implementation follows M1.

## Running the TCK

```bash
# Weld, embedded in the JVM of the tests
mvn verify -pl langchain4j-cdi-agentic-ai/langchain4j-cdi-agentic-ai-tck -am

# A WildFly that the build downloads, starts and stops
mvn verify -Pwildfly -pl langchain4j-cdi-agentic-ai/langchain4j-cdi-agentic-ai-tck -am

# Either one against the build-compatible extension
mvn verify -pl langchain4j-cdi-agentic-ai/langchain4j-cdi-agentic-ai-tck -am \
    -Dtck.implementation=langchain4j-cdi-agentic-ai-build-compatible-ext
```

The runner changes nothing of the tests. It has two JUnit extensions that make up for how Arquillian relays them:

- `EmbeddedContainerLifecycleMethods`: with a container embedded in the JVM of the tests, Arquillian skips the `@BeforeEach` methods and never runs them, and the TCK resets its trace recorder there.
- `ServerAbortedTests`: a test that the TCK disables inside the server comes back to the JUnit run of the client as an error; it is reported as aborted.
