package com.example.hetzneriprenewal;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/* Claude: Запрос, у которого таймаут ограничивает весь ответ. В Java 17 таймаут HttpRequest действует только
   до заголовков ответа: если соединение зависло на чтении тела, HttpClient.send() ждёт, пока соединение не
   закроют, — иногда час и больше, и всё это время поток стоит. Здесь ответ целиком, вместе с телом, ждём не
   дольше таймаута самого запроса. */
final class HttpDeadline {

    private HttpDeadline() {
    }

    static HttpResponse<String> send(HttpClient client, HttpRequest request) throws IOException, InterruptedException {
        Duration timeout = request.timeout()
                .orElseThrow(() -> new IllegalArgumentException("У запроса к " + request.uri().getHost() + " не задан таймаут"));
        CompletableFuture<HttpResponse<String>> future = client.sendAsync(request, HttpResponse.BodyHandlers.ofString());
        try {
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            // Claude: в сообщении только хост — в адресе запроса DuckDNS есть токен
            throw new HttpTimeoutException("%s не ответил за %d с".formatted(request.uri().getHost(), timeout.toSeconds()));
        } catch (InterruptedException e) {
            future.cancel(true);
            throw e;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException cause) {
                throw cause;
            }
            throw new IOException(e.getCause());
        }
    }

}
