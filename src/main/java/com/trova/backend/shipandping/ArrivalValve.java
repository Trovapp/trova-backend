package com.trova.backend.shipandping;

import jakarta.servlet.AsyncContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.catalina.connector.Request;
import org.apache.catalina.connector.Response;
import org.apache.catalina.valves.ValveBase;

final class ArrivalValve extends ValveBase {
    static final String RECEIVED = ArrivalValve.class.getName() + ".received";
    static final String CONTAINER = ArrivalValve.class.getName() + ".active";
    private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "::1", "0:0:0:0:0:0:0:1");
    private static final Pattern SECONDS = Pattern.compile("t=[0-9]{1,10}\\.[0-9]{3}");
    private static final Pattern MILLIS = Pattern.compile("[0-9]{13}");
    private final boolean trustLoopbackProxy;
    private final RequestFilter filter;

    ArrivalValve(boolean trustLoopbackProxy, RequestFilter filter) {
        super(true);
        this.filter = filter;
        this.trustLoopbackProxy = trustLoopbackProxy;
    }

    @Override public void invoke(Request request, Response response) throws IOException, ServletException {
        if (!request.getRequestURI().startsWith("/api/") || "OPTIONS".equals(request.getMethod())
                || request.getDispatcherType() != DispatcherType.REQUEST
                || request.getAttribute(RequestFilter.ACTIVE) != null) {
            getNext().invoke(request, response);
            return;
        }
        request.setAttribute(CONTAINER, true);
        String peer = trustLoopbackProxy ? request.getPeerAddr() : null;
        String header = peer != null && LOOPBACK.contains(peer) ? request.getHeader("X-Request-Start") : null;
        long start = arrival(System.currentTimeMillis(), request.getCoyoteRequest().getStartTime(), header);
        if (start > 0) request.setAttribute(RECEIVED, start);
        RequestFilter.Observation observation = filter.begin(request.getRequest(), response.getResponse());
        try {
            getNext().invoke(request, response);
        } finally {
            finishDispatch(request, response, observation);
        }
    }

    private static void finishDispatch(Request request, Response response, RequestFilter.Observation observation) {
        if (observation.listening()) return;
        // An earlier servlet filter can start async and return without reaching RequestFilter.
        if (request.isAsyncStarted()) {
            try {
                AsyncContext context = request.getAsyncContext();
                observation.listen(context);
                observation.arm(Math.max(0, context.getTimeout()));
                return;
            } catch (IllegalStateException alreadyCompleted) {
                // The async cycle ended between inspection and listener registration.
            }
        }
        Exception error = response.getCoyoteResponse().getErrorException();
        observation.end(error instanceof IOException ? "aborted" : null, error);
    }

    static long arrival(long now, long tomcat, String trustedHeader) {
        if (trustedHeader != null && trustedHeader.length() <= 16) {
            long proxy = 0;
            if (SECONDS.matcher(trustedHeader).matches()) {
                proxy = Long.parseLong(trustedHeader.substring(2).replace(".", ""));
            } else if (MILLIS.matcher(trustedHeader).matches()) {
                proxy = Long.parseLong(trustedHeader);
            }
            if (proxy > 0 && proxy <= now && now - proxy <= 600000) return proxy;
        }
        return tomcat > 0 && tomcat <= now ? tomcat : 0;
    }
}
