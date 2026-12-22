package com.lrj.platform.gateway;

import dev.langchain4j.http.client.*;
import dev.langchain4j.http.client.sse.*;
import java.nio.file.Path;
import java.time.Duration;

/** 在真正外发的请求上捕获幂等键，避免 SDK 多次求值动态请求头时关联到未发送的键。 */
final class NexusTransport implements HttpClientBuilder {
    private final HttpClientBuilder delegate = HttpClientBuilderLoader.loadHttpClientBuilder();
    private final String base, alias, application;
    private final Path directory;
    private final int window, output;

    NexusTransport(GatewayClientProperties props, String alias) {
        window = props.getNexusContextWindow();
        output = props.getNexusMaxOutput();
        this.base = props.chatBaseUrl();
        this.alias = alias;
        this.application = props.getNexusApplication();
        this.directory = props.getNexusEventDir().isBlank() ? null : Path.of(props.getNexusEventDir());
    }

    @Override public Duration connectTimeout() { return delegate.connectTimeout(); }
    @Override public Duration readTimeout() { return delegate.readTimeout(); }
    @Override public HttpClientBuilder connectTimeout(Duration value) { delegate.connectTimeout(value); return this; }
    @Override public HttpClientBuilder readTimeout(Duration value) { delegate.readTimeout(value); return this; }

    /** 每次调用单独记录。流式请求仅在收到 DONE 后标记为完整交付。 */
    @Override public HttpClient build() {
        var client = delegate.build();
        return new HttpClient() {
            @Override public SuccessfulHttpResponse execute(HttpRequest request) {
                request = NexusContext.fit(request, window, output);
                var call = new NexusCall(base, request.headers(), alias, directory, application);
                try {
                    var response = client.execute(request);
                    call.opened(response.headers());
                    call.readUsage(response.body());
                    call.finish(null, true);
                    return response;
                } catch (RuntimeException error) {
                    call.finish(error, false);
                    throw error;
                }
            }

            @Override public void execute(HttpRequest request, ServerSentEventParser parser, ServerSentEventListener listener) {
                request = NexusContext.fit(request, window, output);
                var call = new NexusCall(base, request.headers(), alias, directory, application);
                try {
                    client.execute(request, parser, new ServerSentEventListener() {
                        private boolean done, failed;
                        @Override public void onOpen(SuccessfulHttpResponse response) {
                            call.opened(response.headers());
                            listener.onOpen(response);
                        }
                        private void capture(ServerSentEvent event) {
                            if ("[DONE]".equals(event.data())) done = true;
                            else call.readUsage(event.data());
                        }
                        @Override public void onEvent(ServerSentEvent event, ServerSentEventContext context) {
                            capture(event);
                            listener.onEvent(event, context);
                        }
                        @Override public void onEvent(ServerSentEvent event) {
                            capture(event);
                            listener.onEvent(event);
                        }
                        @Override public void onError(Throwable error) {
                            failed = true;
                            call.finish(error, false);
                            listener.onError(error);
                        }
                        @Override public void onClose() {
                            if (failed) return;
                            if (!done) {
                                var failure = new IllegalStateException("推理流缺少结束帧");
                                call.finish(failure, false);
                                listener.onError(failure);
                                return;
                            }
                            call.finish(null, true);
                            listener.onClose();
                        }
                    });
                } catch (RuntimeException error) {
                    call.finish(error, false);
                    throw error;
                }
            }
        };
    }
}
