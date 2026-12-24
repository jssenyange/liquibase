package liquibase.translator.claude

import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.sun.net.httpserver.HttpServer
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import liquibase.Scope
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Definition
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.Request
import liquibase.diff.output.changelog.portable.DatabaseObjectTranslator.TranslationException
import spock.lang.Specification
import spock.lang.Unroll

/**
 * Talks to a server in this process, never to the real one.
 */
class ClaudeTranslatorTest extends Specification {

    static final String KEY = "test-key-that-must-not-show-up"

    def received = []
    def headers = []
    int status = 200
    String body
    HttpServer server

    def setup() {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            headers << exchange.requestHeaders.collectEntries { name, values -> [name.toLowerCase(), values.join(",")] }
            received << exchange.requestBody.text
            def bytes = body.getBytes("UTF-8")
            exchange.responseHeaders.add("Content-Type", status == 200 ? "text/event-stream" : "application/json")
            exchange.sendResponseHeaders(status, bytes.length)
            exchange.responseBody.withCloseable { it.write(bytes) }
        }
        server.start()
    }

    def cleanup() {
        server.stop(0)
    }

    ClaudeTranslator translator() {
        return new ClaudeTranslator(AnthropicOkHttpClient.builder().apiKey(KEY).baseUrl("http://127.0.0.1:${server.address.port}".toString()).maxRetries(0).build())
    }

    static String stream(String text, String stopReason = "end_turn") {
        def events = [
                [type: "message_start", message: [id: "msg_1", type: "message", role: "assistant", model: "claude-opus-5-6", content: [], stop_reason: null, stop_sequence: null,
                                                  usage: [input_tokens: 1, output_tokens: 1]]],
                [type: "content_block_start", index: 0, content_block: [type: "text", text: "", citations: null]],
                [type: "content_block_delta", index: 0, delta: [type: "text_delta", text: text]],
                [type: "content_block_stop", index: 0],
                [type: "message_delta", delta: [stop_reason: stopReason, stop_sequence: null], usage: [output_tokens: 5]],
                [type: "message_stop"]]
        return events.collect { "event: ${it.type}\ndata: ${JsonOutput.toJson(it)}\n\n" }.join("")
    }

    static Request request(boolean replaces = false) {
        return new Request("trigger", "audit", "orders", replaces, "CREATE TRIGGER audit ON orders AFTER INSERT AS SELECT 1", "mssql", "postgresql",
                [new Definition("table", "orders", "CREATE TABLE orders (id int)", "CREATE TABLE orders (id integer)"), new Definition("function", "label", "CREATE FUNCTION label", null)])
    }

    def "returns the statements and notes"() {
        given:
        body = stream(JsonOutput.toJson([statements: ["CREATE FUNCTION audit_fn", "CREATE TRIGGER audit"], notes: ["Runs once per row."]]))

        when:
        def result = translator().translate(request(), "claude-opus-5-6")

        then:
        result.statements() == ["CREATE FUNCTION audit_fn", "CREATE TRIGGER audit"]
        result.notes() == ["Runs once per row."]
        result.model() == "Claude (claude-opus-5-6)"
    }

    def "asks for structured output from the chosen model, with a fallback"() {
        given:
        body = stream(JsonOutput.toJson([statements: [], notes: []]))

        when:
        translator().translate(request(), "claude-opus-5-5")
        def sent = new JsonSlurper().parseText(received[0])

        then:
        sent.model == "claude-opus-5-5"
        sent.stream
        sent.fallbacks == "default"
        sent.output_config.effort == "high"
        sent.output_config.format.type == "json_schema"
        sent.output_config.format.schema.get("properties").keySet() == ["statements", "notes"] as Set
        headers[0]["anthropic-beta"].contains("server-side-fallback-2026-07-01")
        !sent.containsKey("thinking")

        and: "it has what is needed, and the key is only in its header"
        def question = sent.messages[0].content.toString()
        question.contains("CREATE TRIGGER audit ON orders AFTER INSERT")
        question.contains("CREATE TABLE orders (id integer)")
        question.contains("not there yet")
        headers[0].count { it.value.contains(KEY) } == 1
        !received[0].contains(KEY)
    }

    @Unroll
    def "an answer that ends with #stop is not used"() {
        given:
        body = stream(text, stop)

        when:
        translator().translate(request(), "claude-opus-5-6")

        then:
        def e = thrown(TranslationException)
        e.message.contains(message)
        !e.permanent

        where:
        stop                        | text                | message
        "refusal"                   | ""                  | "declined"
        "max_tokens"                | '{"statements": ["' | "too long"
        "schema_enforcement_failed" | "Sorry"             | "incomplete"
        "end_turn"                  | "Sorry"             | "answer"
        "end_turn"                  | '{"notes": []}'     | "answer"
    }

    @Unroll
    def "status #code with '#reason' is permanent: #permanent"() {
        given:
        status = code
        body = JsonOutput.toJson([type: "error", error: [type: type, message: reason]])

        when:
        translator().translate(request(), "claude-opus-5-6")

        then:
        def e = thrown(TranslationException)
        e.permanent == permanent
        e.message.contains(reason)
        e.message.contains("ANTHROPIC_API_KEY") == (code == 401)
        !e.message.contains(KEY)

        where:
        code | type                    | reason                 | permanent
        401  | "authentication_error"  | "invalid x-api-key"    | true
        404  | "not_found_error"       | "model: nothing"       | true
        400  | "invalid_request_error" | "credit balance"       | true
        400  | "invalid_request_error" | "prompt is too long"   | false
        429  | "rate_limit_error"      | "slow down"            | false
        529  | "overloaded_error"      | "Overloaded"           | false
        500  | "api_error"             | "Internal"             | false
    }

    def "an unreachable server is not the end"() {
        given:
        def translator = translator()
        server.stop(0)

        when:
        translator.translate(request(), "claude-opus-5-6")

        then:
        def e = thrown(TranslationException)
        !e.permanent
    }

    def "only a replacement may drop something"() {
        expect:
        Prompt.system(request(false)).contains("don't drop anything")
        Prompt.system(request(true)).contains("CREATE OR REPLACE where possible")
        !Prompt.system(request(true)).contains("%s")
    }

    def "Liquibase finds it"() {
        expect:
        Scope.currentScope.serviceLocator.findInstances(DatabaseObjectTranslator)*.class == [ClaudeTranslator]
    }
}
