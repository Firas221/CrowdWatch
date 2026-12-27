package crowdwatch.net;

import crowdwatch.core.UnitChannel;
import crowdwatch.model.Unit;
import crowdwatch.model.UnitMessage;
import crowdwatch.util.Http;
import crowdwatch.util.Json;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Sends every unit message to a radio or messaging gateway over HTTP.
 * <p>
 * Most digital radio dispatch systems (DMR/TETRA text messaging or text-to-speech), SMS
 * providers and pager systems can accept messages through an HTTP endpoint or a small bridge
 * program. This channel POSTs one JSON object per message:
 * <pre>
 * {"unit":"A03","name":"Medical Responder 1","kind":"TASK","incident":1004,
 *  "time":"2026-12-01T09:00","text":"TASK I1004 CRITICAL: ..."}
 * </pre>
 * The gateway maps the unit ID to a radio ID or phone number. Up to {@value #PARALLEL} messages to different units are
 * sent at the same time. A reply other than 2xx, or no complete reply within {@value #LIMIT_SECONDS} seconds, counts as a
 * failed delivery: the message is tried again and the control room gets a DELIVERY alert. A gateway may therefore get the
 * same message twice. Configure it with a {@code gateway:} line in the venue file.
 */
public class HttpGatewayChannel implements UnitChannel {
    static final int PARALLEL = 4, LIMIT_SECONDS = 5;

    private final URI url;
    // the longest time for one message, the gateway's answer included
    private final Duration limit;
    private final HttpClient client;

    /** @param url the gateway's address, e.g. https://radio-gateway.example/send */
    public HttpGatewayChannel(String url) {
        this(url, Duration.ofSeconds(LIMIT_SECONDS));
    }

    HttpGatewayChannel(String url, Duration limit) {
        this.url = URI.create(url.trim());
        this.limit = limit;
        this.client = Http.client(limit);
    }

    /** @return "Radio gateway" */
    @Override
    public String name() {
        return "Radio gateway";
    }

    @Override
    public int parallel() {
        return PARALLEL;
    }

    /**
     * Posts the message as JSON.
     *
     * @throws IOException if the gateway cannot be reached or does not answer 2xx in time
     */
    @Override
    public void deliver(Unit unit, UnitMessage message) throws Exception {
        post(new Json()
                .object()
                .put("unit", unit.id)
                .put("name", unit.name)
                .put("kind", message.kind.name())
                .put("incident", message.incidentId)
                .put("time", message.time.toString())
                .put("text", message.text)
                .put("sign", message.sign));
    }

    /** Posts an approved public message with unit "PUBLIC" and kind "ANNOUNCE", for screens and the PA. */
    @Override
    public void announce(String text) throws Exception {
        post(new Json()
                .object()
                .put("unit", "PUBLIC")
                .put("name", "Public signs and PA")
                .put("kind", "ANNOUNCE")
                .put("incident", 0)
                .put("text", text));
    }

    private void post(Json message) throws IOException, InterruptedException {
        HttpRequest rq = HttpRequest.newBuilder(url)
                .timeout(limit)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(message.end().toString()))
                .build();
        int code = Http.send(client, rq, HttpResponse.BodyHandlers.discarding(), limit).statusCode();
        if (code / 100 != 2) throw new IOException("gateway answered " + code);
    }
}
