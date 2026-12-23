package crowdwatch.util;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;

/**
 * Outgoing web requests with one time limit for all of it: connecting, sending, and the whole answer.
 * <p>
 * The JDK's own {@link HttpRequest.Builder#timeout} stops counting when the first line of the answer arrives. A server
 * that starts to answer and then hangs would be waited for for ever, and everything queued behind the request with it.
 */
public final class Http {
    private Http() {}

    /** @return a client that speaks plain HTTP/1.1, which every gateway and sensor hub understands */
    public static HttpClient client(Duration connect) {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(connect)
                .build();
    }

    /**
     * Sends a request and waits for the complete answer.
     *
     * @param limit the longest time for everything; the connection is given up after it
     * @throws IOException if there is no complete answer in time, or the connection failed
     */
    public static <T> HttpResponse<T> send(
            HttpClient http, HttpRequest rq, HttpResponse.BodyHandler<T> body, Duration limit)
            throws IOException, InterruptedException {
        return finish(http.sendAsync(rq, body), limit);
    }

    /** Waits for a request sent with {@link HttpClient#sendAsync} (the future it returned itself, so it can be given up). */
    public static <T> T finish(CompletableFuture<T> sent, Duration limit) throws IOException, InterruptedException {
        try {
            return sent.get(Math.max(1, limit.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            sent.cancel(true);
            throw new HttpTimeoutException("no complete answer within " + text(limit));
        } catch (InterruptedException e) {
            sent.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            Throwable why = e.getCause();
            if (why instanceof IOException io) throw io;
            if (why instanceof Error error) throw error;
            throw new IOException(String.valueOf(why.getMessage()), why);
        }
    }

    /**
     * Fetches something large into a file. It may take as long as it needs while more arrives.
     *
     * @param stall    how long nothing may arrive
     * @param giveUp   asked every second; true ends the download (null: never)
     */
    public static HttpResponse<Path> download(
            HttpClient http, HttpRequest rq, Path to, Duration stall, BooleanSupplier giveUp)
            throws IOException, InterruptedException {
        CompletableFuture<HttpResponse<Path>> sent = http.sendAsync(rq, HttpResponse.BodyHandlers.ofFile(to));
        long size = -1, grew = System.nanoTime();
        while (!sent.isDone()) {
            try {
                sent.get(1, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                long now = Files.exists(to) ? Files.size(to) : 0;
                if (now != size) {
                    size = now;
                    grew = System.nanoTime();
                }
                boolean stalled = System.nanoTime() - grew > stall.toNanos();
                if (!stalled && (giveUp == null || !giveUp.getAsBoolean())) continue;
                sent.cancel(true);
                throw new HttpTimeoutException(stalled ? "nothing arrived for " + text(stall) : "the server is gone");
            } catch (ExecutionException e) {
                break; // finish says what it was
            } catch (InterruptedException e) {
                sent.cancel(true);
                throw e;
            }
        }
        return finish(sent, Duration.ofSeconds(1));
    }

    private static String text(Duration d) {
        return d.toMillis() % 1000 == 0 ? d.toSeconds() + " s" : d.toMillis() + " ms";
    }

    /** @return what went wrong with a request, short enough for an alert */
    public static String why(Throwable e) {
        String m = e.getMessage();
        if (e instanceof java.net.ConnectException && (m == null || m.isBlank())) return "no connection";
        return m == null || m.isBlank() ? e.getClass().getSimpleName() : m;
    }
}
