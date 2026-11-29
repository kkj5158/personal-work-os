package com.kafka.backend.log;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.Flow;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

class ThreadsGraphTest {
    @Test
    @SuppressWarnings("unchecked")
    void containerCreationSupportsTextSingleAndCarouselBeforeExplicitPublish() throws Exception {
        var client = mock(HttpClient.class);
        var graph = new ThreadsGraph(new ObjectMapper(), client);
        when(client.send(any(), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            var response = (HttpResponse<InputStream>) mock(HttpResponse.class);
            when(response.statusCode()).thenReturn(200);
            var body = request.uri().getPath().endsWith("/threads_publish") ? "{\"id\":\"987\"}"
                : request.method().equals("GET") ? "{\"status\":\"FINISHED\"}" : "{\"id\":\"123\"}";
            when(response.body()).thenReturn(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
            return response;
        });
        assertEquals("123", graph.create("fixture", "42", "synthetic post", List.of()));
        assertEquals("123", graph.create("fixture", "42", "", List.of("https://example.invalid/one.png")));
        assertEquals("123", graph.create("fixture", "42", "synthetic album",
                List.of("https://example.invalid/one.png", "https://example.invalid/two.png")));
        assertEquals("FINISHED", graph.status("fixture", "123"));
        assertEquals("987", graph.publish("fixture", "42", "123"));

        var captured = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client, times(7)).send(captured.capture(), any(HttpResponse.BodyHandler.class));
        var calls = captured.getAllValues();
        assertTrue(body(calls.get(0)).contains("media_type=TEXT"));
        assertTrue(body(calls.get(1)).contains("media_type=IMAGE"));
        assertTrue(body(calls.get(2)).contains("is_carousel_item=true"));
        assertTrue(body(calls.get(3)).contains("is_carousel_item=true"));
        assertTrue(body(calls.get(4)).contains("media_type=CAROUSEL"));
        assertTrue(body(calls.get(4)).contains("children=123%2C123"));
        assertEquals("/v1.0/42/threads_publish", calls.getLast().uri().getPath());
        assertTrue(body(calls.getLast()).contains("creation_id=123"));
        assertTrue(calls.stream().allMatch(call -> "graph.threads.com".equals(call.uri().getHost())));
    }

    private static String body(HttpRequest request) {
        var output = new ByteArrayOutputStream();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { subscription.request(Long.MAX_VALUE); }
            public void onNext(ByteBuffer data) { while (data.hasRemaining()) output.write(data.get()); }
            public void onError(Throwable error) { throw new AssertionError(error); }
            public void onComplete() {}
        });
        return output.toString(StandardCharsets.UTF_8);
    }
}
