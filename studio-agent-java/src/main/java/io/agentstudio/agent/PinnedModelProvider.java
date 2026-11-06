package io.agentstudio.agent;

import io.agentscope.core.model.Model;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.spi.ModelProvider;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;
import java.util.function.Function;
import java.security.MessageDigest;
import java.net.URI;
import java.net.http.*;
import java.time.Duration;

/** Official ModelProvider SPI only: ReAct, tools, state and events stay in the official Service. */
public final class PinnedModelProvider implements ModelProvider {
    private final Path directory;
    private final Set<String> allowedEndpoints;
    private final Function<String,String> credentials;
    public PinnedModelProvider() {
        this(Path.of(System.getenv().getOrDefault("STUDIO_MODEL_PIN_DIRECTORY",".missing-model-pins")),
            Set.of(System.getenv().getOrDefault("STUDIO_MODEL_ALLOWED_ENDPOINTS","").split(",")),System::getenv);
    }
    PinnedModelProvider(Path directory,Set<String> allowedEndpoints,Function<String,String> credentials) {
        this.directory=directory.toAbsolutePath(); this.allowedEndpoints=Set.copyOf(allowedEndpoints);this.credentials=credentials;
    }
    @Override public String providerId() { return "studio"; }
    @Override public boolean supports(String modelId) { return modelId!=null && modelId.matches("studio:[a-f0-9]{64}"); }
    private String platformCredential(String fingerprint)throws Exception {
        String configured=credentials.apply("STUDIO_PLATFORM_RESOURCE_URL"),token=credentials.apply("STUDIO_PLATFORM_RESOURCE_TOKEN");
        if(configured==null||token==null||token.length()<32)throw new IllegalArgumentException("Platform model resolver unavailable");
        URI base=URI.create(configured);
        if(!"http".equals(base.getScheme())||!Set.of("127.0.0.1","localhost").contains(base.getHost())||base.getUserInfo()!=null)throw new IllegalArgumentException("Invalid platform model resolver");
        var http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
        var request=HttpRequest.newBuilder(base.resolve("/internal/agent-models/"+fingerprint)).timeout(Duration.ofSeconds(10)).header("Authorization","Bearer "+token).GET().build();
        var response=http.send(request,HttpResponse.BodyHandlers.ofByteArray());
        if(response.statusCode()!=200||response.body().length>16384)throw new IllegalArgumentException("Platform credential unavailable");
        var payload=new ObjectMapper().readTree(response.body());
        if(!fingerprint.equals(payload.path("fingerprint").asText()))throw new IllegalArgumentException("Platform credential fingerprint mismatch");
        return payload.path("apiKey").asText();
    }
    private static Set<String> derivedApproval(String base,String target,String exact,Set<String> approved) {
        if(exact!=null||!approved.contains(base))return approved;
        var copy=new HashSet<>(approved);copy.add(target);return Set.copyOf(copy);
    }
    @Override public Model create(String modelId) {
        if(!supports(modelId))throw new IllegalArgumentException("Invalid pinned model identifier");
        try {
            String fingerprint=modelId.substring(7); Path path=directory.resolve(fingerprint+".json");
            if(Files.isSymbolicLink(path) || Files.size(path)>65536)throw new IllegalArgumentException("Invalid model pin file");
            byte[] bytes=Files.readAllBytes(path);
            if(!fingerprint.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))))throw new IllegalArgumentException("Model pin fingerprint mismatch");
            var config=new ObjectMapper().readTree(bytes);
            String endpoint=config.path("baseUrl").asText();
            String exact=config.has("requestUrl")?config.path("requestUrl").asText():null;
            if(exact!=null&&exact.isBlank())throw new IllegalArgumentException("Invalid exact model endpoint");
            String reference=config.path("credentialRef").asText();
            String key;
            if(reference.equals("platform-version")) {
                // Only the platform can attest a persisted, scoped immutable model pin.
                key=platformCredential(fingerprint);
            } else {
                if(!allowedEndpoints.contains(exact==null?endpoint:exact))throw new IllegalArgumentException("Model endpoint not allowed");
                if(!reference.matches("[A-Z][A-Z0-9_]{0,63}"))throw new IllegalArgumentException("Invalid credential reference");
                key=credentials.apply(reference);
            }
            if(key==null || key.isBlank())throw new IllegalArgumentException("Model credential unavailable");
            long timeoutMs=config.path("requestTimeoutMs").asLong(120000);
            if(timeoutMs<1000||timeoutMs>600000)throw new IllegalArgumentException("Invalid model request timeout");
            var timeout=Duration.ofMillis(timeoutMs);
            if(config.path("adapter").asText().equals("openai-responses")) {
                String target=exact==null?endpoint.replaceAll("/$","")+"/responses":exact;
                Set<String> permitted=derivedApproval(endpoint,target,exact,allowedEndpoints);
                var transport=new ResponsesPinnedTransport(target,key,config.path("parameters"),permitted,timeout);
                var original=com.openai.client.okhttp.OpenAIOkHttpClient.builder().apiKey(key).baseUrl("https://adapter.invalid/v1").maxRetries(0).timeout(timeout).build();
                var client=original.withOptions(options->options.httpClient(transport).maxRetries(0));original.close();
                var options=GenerateOptions.builder().executionConfig(io.agentscope.core.model.ExecutionConfig.builder().timeout(timeout).maxAttempts(1).build());
                return new SingleAttemptModel(io.agentscope.extensions.model.openaiofficial.OpenAIResponsesChatModel.builder().modelName(config.path("modelName").asText()).baseUrl("https://adapter.invalid/v1").apiKey(key).stream(true).generateOptions(options.build()).client(client).build(),timeout);
            }
            if(config.path("adapter").asText().equals("anthropic")) {
                String target=exact==null?endpoint.replaceAll("/$","")+"/messages":exact;
                var transport=new AnthropicPinnedTransport(target,key,config.path("parameters"),derivedApproval(endpoint,target,exact,allowedEndpoints),timeout);
                var original=com.anthropic.client.okhttp.AnthropicOkHttpClient.builder().apiKey(key).baseUrl("https://adapter.invalid").maxRetries(0).timeout(timeout).build();
                var client=original.withOptions(options->options.httpClient(transport).maxRetries(0));original.close();
                var options=GenerateOptions.builder().executionConfig(io.agentscope.core.model.ExecutionConfig.builder().timeout(timeout).maxAttempts(1).build());
                if(config.path("parameters").has("max_tokens"))options.maxTokens(config.path("parameters").path("max_tokens").asInt());
                return new SingleAttemptModel(io.agentscope.extensions.model.anthropic.AnthropicChatModel.builder().modelName(config.path("modelName").asText()).baseUrl("https://adapter.invalid").apiKey(key).stream(true).defaultOptions(options.build()).client(client).build(),timeout);
            }
            if(!Set.of("openai", "").contains(config.path("adapter").asText()))throw new IllegalArgumentException("Unsupported pinned model adapter");
            var transport=PinnedModelTransport.configured(endpoint,exact,allowedEndpoints,timeout,config.path("parameters"));
            var options=GenerateOptions.builder().executionConfig(io.agentscope.core.model.ExecutionConfig.builder().timeout(timeout).maxAttempts(1).build()); var parameters=config.path("parameters");
            if(parameters.has("temperature"))options.temperature(parameters.path("temperature").doubleValue());
            if(parameters.has("top_p"))options.topP(parameters.path("top_p").doubleValue());
            if(parameters.has("max_tokens"))options.maxTokens(parameters.path("max_tokens").intValue());
            return new SingleAttemptModel(OpenAIChatModel.builder().modelName(config.path("modelName").asText()).baseUrl(exact==null?endpoint:"https://adapter.invalid/v1").apiKey(key).stream(true).httpTransport(transport).generateOptions(options.build()).build(),timeout);
        }catch(IllegalArgumentException e){throw e;}
        catch(Exception e){throw new IllegalArgumentException("Pinned model configuration unavailable");}
    }
}
