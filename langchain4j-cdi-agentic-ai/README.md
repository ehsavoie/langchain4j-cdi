# LangChain4j CDI: Jakarta Agentic AI

An implementation of [Jakarta Agentic AI](https://jakarta.ee/specifications/agentic-ai/1.0/) 1.0.0 (the development snapshot after 1.0.0-M1) on top of LangChain4j CDI: agents are CDI bean classes annotated with `jakarta.ai.agent.Agent`, and their `jakarta.ai.agent.LargeLanguageModel` sends its prompts to a LangChain4j `ChatModel` bean.

The usage guide is [docs/content/jakarta-agentic-ai.md](../docs/content/jakarta-agentic-ai.md).

## Modules

| Module | Content |
|---|---|
| `langchain4j-cdi-agentic-ai-runtime` | The workflow engine, the `@WorkflowScoped` context, the `LargeLanguageModel`, and what the application may use beyond the specification: `AgentRunner`, `@LlmSettings`, `@SubAgent` |
| `langchain4j-cdi-agentic-ai-portable-ext` | The portable CDI extension: WildFly, GlassFish, Liberty, Weld |
| `langchain4j-cdi-agentic-ai-build-compatible-ext` | The build-compatible extension for Quarkus and Helidon |
| `langchain4j-cdi-agentic-ai-tck` | Runs the TCK of the specification. Not published |

## Status

- The TCK of the development snapshot `1.0.0-SNAPSHOT` (published 2026-12-15) passes on Weld (embedded) and on WildFly 38: 99 tests run, none fails, none is skipped.
- The build-compatible extension passes the same TCK on Weld and on WildFly (`-Dtck.implementation=langchain4j-cdi-agentic-ai-build-compatible-ext`), and has integration tests on Quarkus and Helidon (`langchain4j-cdi-integration-tests`). The TCK is not run on Quarkus or Helidon themselves.
- The TCK exercises the `LargeLanguageModel` of this implementation: the runner sets up the model behind it as the TCK guide asks ("Setting up the model"), with `TckChatModel`.
- The specification is a draft and the snapshot changes until 1.0. Since M1, `@HandleException` is renamed `@OnException`, `@Agent` is a stereotype whose default scope is `@WorkflowScoped`, and an invalid agent is a deployment error.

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

The runner changes nothing of the tests. What it adds:

- `TckChatModel`, added to every test archive by `TckModelArchive`: the model the TCK guide asks for, the default `ChatModel` bean of the `LargeLanguageModel`. It fails on `[tck:fail]`, answers the earlier prompts of the workflow to `[tck:history]`, and the prompt itself otherwise.
- `EmbeddedContainerLifecycleMethods`: with a container embedded in the JVM of the tests, Arquillian skips the `@BeforeEach` methods and never runs them, and the TCK resets its trace recorder there.
- On WildFly, `ImplementationLibraries` puts the implementation in `WEB-INF/lib` of every archive, the `@ShouldThrowException` ones included (Arquillian gives those to no archive processor). The API is a module of the server, `jakarta.ai.agent.api`, which the archives depend on with its annotations: `SignatureTests` reads the API from the file system, and WildFly only takes `@Agent` and `@WorkflowScoped` as bean defining annotations from an index it sees.
- On WildFly, `ServerDeploymentExceptions` takes the place of the `DeploymentExceptionTransformer` of the adapter, which reports a refused deployment with the messages of the server only: it gives back the CDI `DeploymentException`.
