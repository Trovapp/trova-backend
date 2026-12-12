package com.trova.backend.photo;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 외부 이미지 받기(T51).
 * - 마감은 헤더까지가 아니라 리다이렉트·본문 전체에 건다(TOTAL_TIMEOUT). 본문을 천천히 흘려 보내는 서버가 요청 스레드를 잡지 못하게.
 * - 리다이렉트는 직접 따라가며(최대 MAX_REDIRECTS) 매 주소의 호스트를 풀어 사설·루프백·링크로컬 등 내부 주소면 거부한다.
 *   검사 뒤 HttpClient가 다시 이름을 푸는 사이의 DNS 바꿔치기(rebinding)까지는 막지 않는다 — 받은 바이트는 이미지 축소에만 쓰고
 *   응답으로 돌려주지 않으므로 남는 위험은 작다.
 */
@Component
public class ImageFetcherImpl implements ImageFetcher {

    static final int MAX_BYTES = 4 * 1024 * 1024;
    static final int MAX_REDIRECTS = 3;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    static final Duration TOTAL_TIMEOUT = Duration.ofSeconds(5);
    // 앱(React Native Image)이 보내는 것과 비슷하게 — Referer 없이, 흔한 모바일 UA.
    private static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Mobile";

    /** 이 주소로 연결해도 되는지. 이름을 풀지 못하면 IOException(일시 실패로 본다). */
    interface AddressGuard {
        boolean allows(URI uri) throws IOException;
    }

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();
    private final Duration totalTimeout;
    private final boolean httpsOnly;
    private final AddressGuard guard;

    @Autowired
    public ImageFetcherImpl() {
        this(TOTAL_TIMEOUT, true, ImageFetcherImpl::isPublicHost);
    }

    ImageFetcherImpl(Duration totalTimeout, boolean httpsOnly, AddressGuard guard) {
        this.totalTimeout = totalTimeout;
        this.httpsOnly = httpsOnly;
        this.guard = guard;
    }

    @Override
    public Result fetch(String url) {
        if (url == null) {
            return Result.rejected();
        }
        long deadline = System.nanoTime() + totalTimeout.toNanos();
        try {
            URI uri = URI.create(url);
            for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
                if (!schemeAllowed(uri) || !guard.allows(uri)) {
                    // 앱은 https만 띄운다(안드로이드 기본 정책). 내부 주소는 따라가지 않는다.
                    return Result.rejected();
                }
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return Result.failed();
                }
                HttpRequest request = HttpRequest.newBuilder(uri)
                        .timeout(Duration.ofNanos(remaining))
                        .header("User-Agent", USER_AGENT)
                        .GET()
                        .build();
                CompletableFuture<HttpResponse<byte[]>> future = httpClient.sendAsync(request, ImageFetcherImpl::imageBody);
                HttpResponse<byte[]> response;
                try {
                    response = future.get(remaining, TimeUnit.NANOSECONDS);
                } catch (TimeoutException e) {
                    future.cancel(true);
                    return Result.failed();
                } catch (InterruptedException e) {
                    // 미리 받던 장을 선택기가 끊을 때(T86) — 요청도 함께 끊어 받던 본문을 더 붙잡지 않는다.
                    future.cancel(true);
                    throw e;
                }
                int status = response.statusCode();
                if (isRedirect(status)) {
                    String location = response.headers().firstValue("Location").orElse(null);
                    if (location == null) {
                        return Result.rejected();
                    }
                    uri = uri.resolve(location);
                    continue;
                }
                if (status == 429 || status >= 500) {
                    return Result.failed();
                }
                byte[] bytes = response.body();
                return bytes == null || bytes.length == 0 ? Result.rejected() : Result.ok(bytes);
            }
            return Result.rejected();
        } catch (ExecutionException e) {
            for (Throwable cause = e.getCause(); cause != null; cause = cause.getCause()) {
                if (cause instanceof TooLargeException) {
                    return Result.rejected();
                }
            }
            return Result.failed();
        } catch (IllegalArgumentException e) {
            return Result.rejected();
        } catch (IOException e) {
            return Result.failed();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Result.failed();
        }
    }

    private boolean schemeAllowed(URI uri) {
        String scheme = uri.getScheme();
        if ("https".equalsIgnoreCase(scheme)) {
            return true;
        }
        return !httpsOnly && "http".equalsIgnoreCase(scheme);
    }

    private static boolean isRedirect(int status) {
        return status == 301 || status == 302 || status == 303 || status == 307 || status == 308;
    }

    /**
     * 200 + image/* 만 본문을 받는다(상한까지). 나머지는 본문을 받지 않고 끊는다.
     * 길이 헤더(Content-Length)가 이미 상한을 넘으면 본문을 받지 않고 바로 거절한다(#593).
     */
    private static HttpResponse.BodySubscriber<byte[]> imageBody(HttpResponse.ResponseInfo info) {
        String type = info.headers().firstValue("Content-Type").orElse("");
        boolean image = info.statusCode() == 200 && type.startsWith("image/");
        long declared = info.headers().firstValueAsLong("Content-Length").orElse(-1L);
        if (image && declared > MAX_BYTES) {
            return new LimitedBytes(MAX_BYTES, true);
        }
        return new LimitedBytes(image ? MAX_BYTES : 0, false);
    }

    static boolean isPublicHost(URI uri) throws UnknownHostException {
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return false;
        }
        for (InetAddress address : InetAddress.getAllByName(host)) {
            if (!isPublicAddress(address)) {
                return false;
            }
        }
        return true;
    }

    static boolean isPublicAddress(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] raw = address.getAddress();
        if (address instanceof Inet6Address) {
            // fc00::/7 고유 로컬(ULA)
            return (raw[0] & 0xFE) != 0xFC;
        }
        int first = raw[0] & 0xFF;
        int second = raw[1] & 0xFF;
        // 100.64.0.0/10 CGNAT, 0.0.0.0/8
        return first != 0 && !(first == 100 && second >= 64 && second <= 127);
    }

    private static final class TooLargeException extends IOException {
        TooLargeException() {
            super("image too large");
        }
    }

    /**
     * 상한까지만 모으는 본문 구독자. limit이 0이면 바로 끊고 null. 넘으면(또는 길이 헤더가 이미 넘으면) 끊고 TooLargeException.
     * 받은 조각(보통 수십 KiB)을 그대로 모았다가 끝날 때 정확한 크기의 배열 하나로 합친다 — ByteArrayOutputStream처럼 두 배씩
     * 늘리며 복사하면 600KiB 이미지 하나에 512KiB·1MiB 버퍼와 최종 복사본까지 큰 배열(G1 Humongous)이 3개 생긴다(#593).
     */
    private static final class LimitedBytes implements HttpResponse.BodySubscriber<byte[]> {

        private final int limit;
        private final boolean declaredTooLarge;
        private final List<byte[]> chunks = new ArrayList<>();
        private int size;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private Flow.Subscription subscription;

        LimitedBytes(int limit, boolean declaredTooLarge) {
            this.limit = limit;
            this.declaredTooLarge = declaredTooLarge;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return result;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredTooLarge) {
                subscription.cancel();
                result.completeExceptionally(new TooLargeException());
                return;
            }
            if (limit == 0) {
                subscription.cancel();
                result.complete(null);
                return;
            }
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (result.isDone()) {
                return;
            }
            for (ByteBuffer buffer : buffers) {
                if (size + buffer.remaining() > limit) {
                    subscription.cancel();
                    chunks.clear();
                    result.completeExceptionally(new TooLargeException());
                    return;
                }
                byte[] chunk = new byte[buffer.remaining()];
                buffer.get(chunk);
                chunks.add(chunk);
                size += chunk.length;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            chunks.clear();
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            if (result.isDone()) {
                return;
            }
            byte[] body = new byte[size];
            int offset = 0;
            for (byte[] chunk : chunks) {
                System.arraycopy(chunk, 0, body, offset, chunk.length);
                offset += chunk.length;
            }
            chunks.clear();
            result.complete(body);
        }
    }
}
