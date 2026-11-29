# PRE-M0 compatibility handoff

## Objective

Verify the Java and Docker environment, review the dependency baseline and evaluate Gemini Developer API integration before technical review. Environment and upstream evidence checked on **2026-11-29**. See the [original PRE-M0 handoff](PRE-M0.md) and [decision register](../decisions.md).

## Actual environment results

| Command or check | Codex PowerShell result |
| --- | --- |
| `java -version` | Oracle Java 25.0.1 LTS, runtime and VM build `25.0.1+8-LTS-27` |
| `javac -version` | `javac 25.0.1` |
| `JAVA_HOME` | Empty at process, user and machine scope as observed from this session |
| `where.exe java` | `C:\Program Files\Common Files\Oracle\Java\javapath\java.exe`, then `C:\Program Files (x86)\Common Files\Oracle\Java\java8path\java.exe` |
| Explicit Temurin path | Both `java.exe` and `javac.exe` under `%USERPROFILE%\.jdks\temurin-21.0.13.1\bin` reported 21.0.13.1. Runtime build `21.0.13.1+2-LTS`. |
| `docker version` | PowerShell `CommandNotFoundException`. No client, server or API version obtained. |
| `docker compose version` | PowerShell `CommandNotFoundException`. No Compose version obtained. |
| Docker fallback probes | Standard Docker Desktop CLI path under `C:\Program Files\Docker\Docker\resources\bin` was absent. The `com.docker.service` lookup returned no match. |

The developer confirmed permanent host Java 21 configuration and working Docker Desktop and Compose in IntelliJ. The Codex environment observations describe a different shell view. Docker failed at executable discovery, before daemon access. The checks establish neither a sandbox daemon denial nor a host installation failure.

## Recommended dependency versions

| Component | Pin |
| --- | --- |
| JDK | Temurin 21.0.13.1 with Java 21 compilation target |
| Spring Boot / Spring AI BOM | 4.2.0 / 2.1.0 |
| Gemini chat starter | `org.springframework.ai:spring-ai-starter-model-google-genai:2.1.0` |
| Maven / Wrapper | 3.10.2 / 3.3.4, only-script |
| Flyway core and PostgreSQL module | 12.11.0 |
| PostgreSQL / JDBC | 16.16 / 42.7.14 |
| Testcontainers BOM | 2.0.5 |
| WireMock standalone | 3.13.2, test scope |

The older public Spring pairing is technically aligned, but Spring lists subsequent patches for those lines as enterprise. Spring AI 2.1.0 explicitly targets Boot 4.2. The recommended pair has current public releases and requires adapting the V3 guide to modular Boot starters, Jackson 3 and Spring AI's revised tool calling. The Boot BOM supplies Flyway, JDBC and Testcontainers. Testcontainers 2.x defaults to Docker API 1.44 from 2.0.2. The installed daemon's API range and actual connectivity remain unknown. [Spring release calendar](https://spring.io/projects/) · [Spring AI 2.1 GA](https://spring.io/blog/2026/11/20/spring-ai-2-1-0-GA-available-now/) · [Dependency evidence and exact artifact links](../decisions.md#pre-m0-compatibility-recommendation)

## Gemini Developer API

| Area | Documented capability and PRE-M0 recommendation |
| --- | --- |
| Model | Pin stable `gemini-3.8-flash` with `spring.ai.google.genai.chat.model`. Google documents function calling and structured output. Spring exposes a string model setting. Verify the exact ID on the selected endpoint and pinned SDK. [Model card](https://aistudio.google.com/docs/models/gemini-3.8-flash) · [Spring integration](https://docs.spring.io/spring-ai/reference/api/chat/google-genai-chat.html) |
| Free tier and quotas | Standard model input and output are listed as free for eligible projects. Eligibility depends on supported region, account and terms. Google directs users to AI Studio for active model/project RPM, input TPM and RPD. Published documentation does not establish a fixed quota for this project. Limits are per project, daily requests reset at midnight Pacific, and capacity can vary. [Pricing](https://aistudio.google.com/docs/pricing#gemini-3.8-flash) · [Rate limits](https://aistudio.google.com/docs/rate-limits) · [Available regions](https://aistudio.google.com/docs/available-regions) |
| Starter and credentials | The exact chat starter above uses `spring.ai.google.genai.api-key` for direct Developer API authentication. The key belongs to an AI Studio/Google project. Vertex AI and Cloud billing are unnecessary for eligible free-tier access. Google documents linking billing for paid tier upgrades. Keep live integration opt-in and paid inference disabled by default. [Spring integration](https://docs.spring.io/spring-ai/reference/api/chat/google-genai-chat.html) · [Google API keys](https://aistudio.google.com/docs/api-key) · [Tier upgrade](https://aistudio.google.com/docs/rate-limits#how-to-upgrade-to-the-next-tier) |
| Function calling | Gemini can return function names and arguments and consume tool results in subsequent turns. Keep function-call IDs, thought signatures and part ordering intact across turns. Validate arguments and allow only authorized read tools. [Google function calling](https://aistudio.google.com/docs/function-calling) · [Spring message parts](https://docs.spring.io/spring-ai/reference/api/chat/google-genai-chat.html#_message_parts) |
| Application control | Spring AI 2.x provides a direct `ChatModel` path that lets application code own each model turn and dispatch. The default `ChatClient` tool advisor can execute callbacks and re-invoke the model. Prefer direct calls for hard limits. Check lease, deadline, tool and model budgets before work. [Spring tool calling](https://docs.spring.io/spring-ai/reference/api/tools.html#_chatmodel_tool_calling) |
| Structured output | Gemini supports JSON MIME type plus a supported subset of JSON Schema. Spring exposes structured output options including `outputSchema`. Test the mapped schema and finish reasons, and validate domain rules locally. Prefer separate tool and final-output phases until combined mode is proven on this exact path. [Google structured outputs](https://aistudio.google.com/docs/structured-output) · [Spring options Javadoc](https://docs.spring.io/spring-ai/docs/2.1.x/api/org/springframework/ai/google/genai/GoogleGenAiChatOptions.html) |
| Token usage | The API provides `usageMetadata` including prompt, candidate and total tokens, with thinking, cached and tool-use details when available. Spring exposes chat usage and an extended metadata option. Confirm which counts map through and how absent fields, truncation and streaming behave. [GenerateContent reference](https://aistudio.google.com/api-reference/generate-content) · [Spring options Javadoc](https://docs.spring.io/spring-ai/docs/2.1.x/api/org/springframework/ai/google/genai/GoogleGenAiChatOptions.html) |
| Timeout and cancellation | Google Java SDK documents a millisecond request timeout in `HttpOptions`. Spring offers synchronous and streaming chat APIs. Test the actual SDK and configuration path, worker deadline, transport behavior and streaming cancellation. A local cancellation or timeout provides no verified guarantee of server termination or zero token usage. [Google Java SDK options](https://github.com/googleapis/java-genai/blob/main/src/main/java/com/google/genai/types/HttpOptions.java) · [Spring model Javadoc](https://docs.spring.io/spring-ai/docs/current/api/org/springframework/ai/google/genai/GoogleGenAiChatModel.html) |
| Throttling and retries | Quota exhaustion can return HTTP 429 `RESOURCE_EXHAUSTED`. Spring's model has a retry mechanism, and the Java SDK documents configurable HTTP retries. Verify actual attempt counts for the pinned SDK 1.73.0 and adapter. Use one bounded retry policy, honor usable provider guidance and distinguish temporary throttling, exhausted daily quota, transient failures and permanent errors. [Google troubleshooting](https://aistudio.google.com/docs/troubleshooting) · [Spring model Javadoc](https://docs.spring.io/spring-ai/docs/current/api/org/springframework/ai/google/genai/GoogleGenAiChatModel.html) · [Java SDK options](https://github.com/googleapis/java-genai/blob/main/src/main/java/com/google/genai/types/HttpOptions.java) |
| Free-tier data terms | Google may use unpaid inputs and outputs to improve or develop products and machine learning technology, with possible human review. The unpaid terms give no general fixed prompt/response retention period. The EEA, Switzerland and UK have special data-use and API-client distribution terms. Paid Services exclude product improvement from prompt/response use and allow limited abuse/security/legal logging. Use synthetic fixtures for any separately authorized free-tier smoke. Review terms before sending repository content, which may contain personal or confidential information. [Google terms](https://aistudio.google.com/docs/terms) |
| Paid contingency | Standard USD per million tokens is **$0.75 input / $3.75 output** through 2026-12-31, then **$1.50 / $7.50** from 2027-01-01. Output includes thinking tokens. Caching and optional tools can have separate charges. These figures are for planning. [Google pricing](https://aistudio.google.com/docs/pricing#gemini-3.8-flash) |

## Remaining verification and next steps

1. Obtain technical lead review of the release-line change and open errata, then explicit developer authorization before M0.
2. Capture Java, Docker client/server/API and Compose versions in the working IntelliJ terminal or an equivalent authorized build session. Confirm the Docker daemon API range, image availability and real PostgreSQL container startup.
3. In authorized M0, verify Wrapper distribution integrity and `mvnw.cmd -version`, inspect the effective POM and dependency tree, and run `mvnw.cmd clean verify` under Java 21. Prove separate role startup, Flyway migration/validation against PostgreSQL 16.16 and a WireMock HTTP exchange. Test that provider auto-configuration and credentials are isolated to their authorized role.
4. At the authorized agent milestone, verify mock tool round trips, thought-signature replay, hard caps, invalid tools, malformed or truncated output, missing usage, 429, permanent 4xx, transient 5xx, delayed/aborted transport and lease loss. Count outbound requests across SDK, Spring and application retry layers. Assert no new model or tool work after cancellation or deadline.
5. If separately authorized, check the active quota and terms for the intended project, then use a synthetic fixture for a free-tier smoke of the model, tool calling, structured output and token usage. Require separate approval for any paid inference or use of real repository data.

## Files modified and Git diff summary

- Updated [decisions.md](../decisions.md) and [progress.md](../progress.md), both already untracked at task start.
- Added this untracked handoff. The ten staged additions and the existing tracked working-tree diff in `.gitignore` and `pom.xml` were preserved. No staging, commits or pushes.
- Maven Central returned HTTP 200 for the recommended Boot BOM, Spring AI BOM, Gemini starter, Gemini model module and WireMock POM. The first network attempt was blocked in the shell and the escalated metadata read succeeded. No Maven build, container startup or live LLM request ran.

**PRE-M0 remains UNDER_REVIEW. M0 remains NOT_STARTED.**

