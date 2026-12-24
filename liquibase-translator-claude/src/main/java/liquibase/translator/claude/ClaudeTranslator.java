package liquibase.translator.claude;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.errors.AnthropicException;
import com.anthropic.errors.AnthropicServiceException;
import com.anthropic.errors.CredentialResolutionException;
import com.anthropic.errors.NoCredentialsException;
import com.anthropic.helpers.BetaMessageAccumulator;
import com.anthropic.models.beta.AnthropicBeta;
import com.anthropic.models.beta.messages.BetaOutputConfig;
import com.anthropic.models.beta.messages.BetaRawMessageStreamEvent;
import com.anthropic.models.beta.messages.BetaStopReason;
import com.anthropic.models.beta.messages.MessageCreateParams;
import com.anthropic.models.beta.messages.StructuredMessage;
import com.anthropic.models.beta.messages.StructuredMessageCreateParams;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator;

import java.util.List;
import java.util.Set;

/**
 * Drafts database objects with Claude. The credentials come from the environment, as for every program that uses the
 * Anthropic SDK: <code>ANTHROPIC_API_KEY</code>, or a sign-in made with <code>ant auth login</code>.
 */
public class ClaudeTranslator implements DatabaseObjectTranslator {

    private static final String SIGN_IN = "Set ANTHROPIC_API_KEY, or sign in with 'ant auth login'";
    /** Includes what the model needs for thinking. */
    private static final long MAX_TOKENS = 64_000;
    /** Bad request, not signed in, not paid, not allowed, or a model that doesn't exist. */
    private static final Set<Integer> PERMANENT = Set.of(400, 401, 402, 403, 404);

    /**
     * The answer.
     */
    public record Draft(
            @JsonPropertyDescription("The statements that create the object, in the order in which they have to run. Empty if there is no equivalent.")
            List<String> statements,
            @JsonPropertyDescription("One short sentence for each difference in behaviour that a reviewer has to know about, or the reason why there is no equivalent. Empty if there is nothing to tell.")
            List<String> notes) {
    }

    private AnthropicClient client;

    public ClaudeTranslator() {
    }

    ClaudeTranslator(AnthropicClient client) {
        this.client = client;
    }

    @Override
    public String getName() {
        return "Claude";
    }

    @Override
    public Translation translate(Request request, String model) throws TranslationException {
        StructuredMessage<Draft> message;
        try {
            if (client == null) {
                client = AnthropicOkHttpClient.fromEnv();
            }
            message = send(request, model);
        } catch (NoCredentialsException | CredentialResolutionException e) {
            throw new TranslationException("there are no credentials for the Claude API. " + SIGN_IN, true, e);
        } catch (AnthropicServiceException e) {
            String reason = e.apiMessage().orElse("status " + e.statusCode());
            boolean aboutThisObject = e.statusCode() == 400 && reason.contains("too long");
            throw new TranslationException("the Claude API refused the request: " + reason + (e.statusCode() == 401 ? ". " + SIGN_IN : ""), PERMANENT.contains(e.statusCode()) && !aboutThisObject, e);
        } catch (AnthropicException | IllegalStateException e) {
            throw new TranslationException("the Claude API gave no usable answer: " + e.getMessage(), false, e);
        }
        return read(message);
    }

    private StructuredMessage<Draft> send(Request request, String model) {
        StructuredMessageCreateParams<Draft> params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(Prompt.system(request))
                .addUserMessage(Prompt.user(request))
                // has another model answer if this one declines
                .addBeta(AnthropicBeta.SERVER_SIDE_FALLBACK_2026_07_01)
                .fallbacksDefault()
                .outputConfig(Draft.class, BetaOutputConfig.Effort.HIGH)
                .build();
        // an answer can take minutes, which a request without a stream may not survive
        BetaMessageAccumulator accumulator = BetaMessageAccumulator.create();
        try (StreamResponse<BetaRawMessageStreamEvent> response = client.beta().messages().createStreaming(params)) {
            response.stream().forEach(accumulator::accumulate);
        }
        return accumulator.message(Draft.class);
    }

    private static Translation read(StructuredMessage<Draft> message) throws TranslationException {
        BetaStopReason stop = message.stopReason().orElse(null);
        if (BetaStopReason.REFUSAL.equals(stop)) {
            throw new TranslationException("Claude declined to translate it", false, null);
        } else if (BetaStopReason.MAX_TOKENS.equals(stop)) {
            throw new TranslationException("the answer was too long", false, null);
        } else if (!BetaStopReason.END_TURN.equals(stop)) {
            throw new TranslationException("the answer is incomplete (" + stop + ")", false, null);
        }
        try {
            Draft draft = message.content().stream().flatMap(block -> block.text().stream()).reduce((earlier, last) -> last)
                    .orElseThrow(() -> new TranslationException("the answer is empty", false, null)).text();
            if (draft == null || draft.statements() == null) {
                throw new TranslationException("the answer has no statements", false, null);
            }
            return new Translation(draft.statements(), draft.notes() == null ? List.of() : draft.notes(), "Claude (" + message.model().asString() + ")");
        } catch (AnthropicException e) {
            throw new TranslationException("the answer can't be read", false, e);
        }
    }
}
