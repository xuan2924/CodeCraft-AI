package ai.codecraft.sandbox;

import ai.codecraft.common.AppProperties;
import ai.codecraft.common.BusinessException;
import ai.codecraft.common.ErrorCode;
import ai.codecraft.sandbox.v1.HealthRequest;
import ai.codecraft.sandbox.v1.HealthResponse;
import ai.codecraft.sandbox.v1.SandboxServiceGrpc;
import io.grpc.CallOptions;
import io.grpc.Channel;
import io.grpc.ClientCall;
import io.grpc.ClientInterceptor;
import io.grpc.ForwardingClientCall;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.Metadata;
import io.grpc.MethodDescriptor;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Lightweight (~80 LOC) multi-node sandbox affinity router.
 * Supports 1..N configured Go sandbox nodes ("nodeId@host:port,..."); local dev defaults to 1 node.
 * Propagates x-rpc-key and X-Request-Id traceId on every gRPC call.
 */
@Component
public class SandboxRouter {
    private static final Metadata.Key<String> RPC_KEY_HEADER = Metadata.Key.of("x-rpc-key", Metadata.ASCII_STRING_MARSHALLER);
    private static final Metadata.Key<String> TRACE_HEADER = Metadata.Key.of("x-request-id", Metadata.ASCII_STRING_MARSHALLER);

    private final Map<String, ManagedChannel> channels = new LinkedHashMap<>();
    private final List<String> nodeIds = new ArrayList<>();
    private final AtomicInteger roundRobin = new AtomicInteger(0);
    private final ClientInterceptor authAndTraceInterceptor;

    public SandboxRouter(AppProperties properties) {
        String rawNodes = properties.sandbox() != null && properties.sandbox().nodes() != null
            ? properties.sandbox().nodes()
            : "default@127.0.0.1:9090";
        String rpcKey = properties.sandbox() != null ? properties.sandbox().rpcKey() : "";
        this.authAndTraceInterceptor = new HeaderInterceptor(rpcKey);

        List<String> entries = new ArrayList<>();
        for (String entry : rawNodes.split(",")) {
            String trimmed = entry.trim();
            if (!trimmed.isEmpty()) {
                entries.add(trimmed);
            }
        }
        if (entries.isEmpty()) {
            throw new IllegalStateException("At least one sandbox node must be configured");
        }

        try {
            int autoIdx = 1;
            for (String trimmed : entries) {
                String nodeId;
                String target;
                int at = trimmed.indexOf('@');
                if (at == 0) {
                    throw new IllegalStateException("Invalid sandbox node entry (empty nodeId): " + trimmed);
                } else if (at > 0) {
                    nodeId = trimmed.substring(0, at).trim();
                    target = trimmed.substring(at + 1).trim();
                    if (nodeId.isEmpty() || target.isEmpty()) {
                        throw new IllegalStateException("Invalid sandbox node entry: " + trimmed);
                    }
                    if (channels.containsKey(nodeId)) {
                        throw new IllegalStateException("Duplicate sandbox nodeId: " + nodeId);
                    }
                } else {
                    target = trimmed;
                    if (entries.size() == 1 && !channels.containsKey("default")) {
                        nodeId = "default";
                    } else {
                        do {
                            nodeId = "default-" + autoIdx++;
                        } while (channels.containsKey(nodeId));
                    }
                }
                ManagedChannel ch = ManagedChannelBuilder.forTarget(target)
                    .usePlaintext()
                    .maxInboundMessageSize(32 * 1024 * 1024)
                    .build();
                channels.put(nodeId, ch);
                nodeIds.add(nodeId);
            }
        } catch (RuntimeException ex) {
            shutdownChannels(channels);
            throw ex;
        }
    }

    public String pickNodeId() {
        int idx = Math.floorMod(roundRobin.getAndIncrement(), nodeIds.size());
        return nodeIds.get(idx);
    }

    public SandboxServiceGrpc.SandboxServiceBlockingStub blocking(String nodeId) {
        return SandboxServiceGrpc.newBlockingStub(resolveChannel(nodeId))
            .withInterceptors(authAndTraceInterceptor);
    }

    public SandboxServiceGrpc.SandboxServiceStub async(String nodeId) {
        return SandboxServiceGrpc.newStub(resolveChannel(nodeId))
            .withInterceptors(authAndTraceInterceptor);
    }

    public Map<String, Object> healthAll() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String id : nodeIds) {
            try {
                HealthResponse res = blocking(id)
                    .withDeadlineAfter(2, TimeUnit.SECONDS)
                    .health(HealthRequest.getDefaultInstance());
                out.put(id, Map.of(
                    "ready", res.getReady(),
                    "activeContainers", res.getActiveContainers(),
                    "maxContainers", res.getMaxContainers(),
                    "problems", res.getLoadedProblemsList()
                ));
            } catch (Exception ex) {
                out.put(id, Map.of("ready", false, "error", ex.getMessage() == null ? "unreachable" : ex.getMessage()));
            }
        }
        return out;
    }

    private ManagedChannel resolveChannel(String nodeId) {
        if (nodeId == null || nodeId.isBlank()) {
            throw new BusinessException(ErrorCode.SANDBOX_ERROR, "Unknown sandbox node: " + nodeId);
        }
        ManagedChannel ch = channels.get(nodeId);
        if (ch == null) {
            throw new BusinessException(ErrorCode.SANDBOX_ERROR, "Unknown sandbox node: " + nodeId);
        }
        return ch;
    }

    @PreDestroy
    public void shutdown() {
        shutdownChannels(channels);
    }

    private static void shutdownChannels(Map<String, ManagedChannel> channels) {
        for (ManagedChannel ch : channels.values()) {
            ch.shutdown();
            try {
                if (!ch.awaitTermination(3, TimeUnit.SECONDS)) {
                    ch.shutdownNow();
                }
            } catch (InterruptedException ex) {
                ch.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    private record HeaderInterceptor(String rpcKey) implements ClientInterceptor {
        @Override
        public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
            MethodDescriptor<ReqT, RespT> method,
            CallOptions callOptions,
            Channel next
        ) {
            return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
                @Override
                public void start(Listener<RespT> responseListener, Metadata headers) {
                    if (rpcKey != null && !rpcKey.isBlank()) {
                        headers.put(RPC_KEY_HEADER, rpcKey);
                    }
                    String traceId = MDC.get("traceId");
                    if (traceId != null && !traceId.isBlank()) {
                        headers.put(TRACE_HEADER, traceId);
                    }
                    super.start(responseListener, headers);
                }
            };
        }

        @Override
        public String toString() {
            return "HeaderInterceptor[rpcKey=" + (rpcKey == null || rpcKey.isBlank() ? "<empty>" : "***") + "]";
        }
    }
}
