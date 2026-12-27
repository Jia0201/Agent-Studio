package io.agentstudio.agent.runtime.gateway;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.Headers;
import io.agentstudio.agent.runtime.spi.RuntimeEvent;
import io.agentstudio.agent.runtime.support.InMemoryEventStore;
import io.agentstudio.contracts.GatewayTurnProtocol;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.*;
import io.netty.channel.nio.NioIoHandler;
import io.netty.channel.socket.nio.NioServerSocketChannel;
import io.netty.handler.codec.http.*;
import io.netty.handler.codec.http.websocketx.*;
import io.netty.handler.timeout.ReadTimeoutHandler;
import io.netty.handler.timeout.WriteTimeoutHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** Authenticate the upgrade, then let Netty handle the handshake, fragmentation and control frames. */
final class GatewayEventSocket implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(GatewayEventSocket.class);
    private static final String ROUTE = GatewayPolicy.SCOPED_PREFIX + "/api/turns/ws";
    private final GatewayTurn turns;
    private final InetSocketAddress address;
    private final RuntimeRegistry registry;
    private final RuntimeAccess access;
    private final Executor workers;
    private final Semaphore slots;
    private final GatewayConfiguration.SocketSettings settings;
    private final EventLoopGroup loops;
    private Channel server;

    GatewayEventSocket(InetSocketAddress address, RuntimeRegistry registry, RuntimeAccess access,
            Executor workers, GatewayConfiguration.SocketSettings settings, TurnEvents.Policy policy) {
        this.turns = new GatewayTurn(registry, policy);
        this.address = address;
        this.registry = registry;
        this.access = access;
        this.workers = workers;
        this.settings = settings;
        this.loops = new MultiThreadIoEventLoopGroup(settings.ioThreads(), NioIoHandler.newFactory());
        this.slots = new Semaphore(settings.limit());
    }

    void start() {
        var protocol = WebSocketServerProtocolConfig.newBuilder()
                .websocketPath(ROUTE)
                .handshakeTimeoutMillis(TimeUnit.SECONDS.toMillis(settings.handshakeSeconds()))
                .maxFramePayloadLength(GatewayPolicy.SCOPED_JSON_MAX_BYTES)
                .withUTF8Validator(true)
                .build();
        var binding = new ServerBootstrap().group(loops).channel(NioServerSocketChannel.class)
                .childOption(ChannelOption.WRITE_BUFFER_WATER_MARK,
                        new WriteBufferWaterMark(1 << 20, GatewayPolicy.SCOPED_JSON_MAX_BYTES))
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override protected void initChannel(Channel channel) {
                        if (!slots.tryAcquire()) {
                            channel.close();
                            return;
                        }
                        channel.closeFuture().addListener(done -> slots.release());
                        var connection = new Connection();
                        channel.pipeline().addLast(new ReadTimeoutHandler(settings.idleSeconds()),
                                new WriteTimeoutHandler(settings.idleSeconds()),
                                new HttpServerCodec(4096, 16384, 8192), new HttpObjectAggregator(0),
                                connection.authorization(), new WebSocketServerProtocolHandler(protocol),
                                new WebSocketFrameAggregator(GatewayPolicy.SCOPED_JSON_MAX_BYTES), connection);
                    }
                }).bind(address).awaitUninterruptibly();
        if (!binding.isSuccess()) throw new IllegalStateException("Gateway WebSocket bind failed", binding.cause());
        server = binding.channel();
    }

    int port() { return ((InetSocketAddress) server.localAddress()).getPort(); }

    @Override public void close() {
        if (server != null) server.close().awaitUninterruptibly();
        loops.shutdownGracefully(0, settings.shutdownSeconds(), TimeUnit.SECONDS).awaitUninterruptibly();
    }

    private final class Connection extends SimpleChannelInboundHandler<WebSocketFrame> {
        private String owner;
        private String namespace;
        private boolean submitAllowed;
        private boolean requested;

        ChannelHandler authorization() {
            return new SimpleChannelInboundHandler<FullHttpRequest>() {
                @Override protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest request) {
                    if (authorize(ctx.channel(), request)) ctx.fireChannelRead(request.retain());
                }
            };
        }

        private boolean authorize(Channel channel, FullHttpRequest request) {
            var headers = new Headers();
            request.headers().forEach(h -> headers.add(h.getKey(), h.getValue()));
            var control = new Headers();
            var authorization = headers.remove("Authorization");
            if (authorization != null) {
                control.put("Authorization", authorization);
                submitAllowed = access.authorized(control, false);
            }
            if (owner != null || !request.decoderResult().isSuccess() || !HttpMethod.GET.equals(request.method())
                    || !ROUTE.equals(request.uri()) || !"13".equals(headers.getFirst("Sec-WebSocket-Version"))
                    || !access.authorized(headers, true) || authorization != null && !submitAllowed) {
                return denyUpgrade(channel, HttpResponseStatus.UNAUTHORIZED);
            }
            var owners = headers.get("X-Studio-Owner");
            if (owners == null || owners.size() != 1
                    || !owners.get(0).matches("[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}/[A-Za-z0-9_-]{1,64}"))
                return denyUpgrade(channel, HttpResponseStatus.FORBIDDEN);
            owner = owners.get(0);
            namespace = headers.getFirst("X-Builder-Internal-User");
            return true;
        }

        @Override protected void channelRead0(ChannelHandlerContext ctx, WebSocketFrame input) {
            if (!(input instanceof TextWebSocketFrame frame) || requested || owner == null) {
                ctx.close();
                return;
            }
            requested = true;
            long receivedAt = System.nanoTime();
            var command = frame.text();
            try {
                workers.execute(() -> handle(ctx.channel(), command, receivedAt));
            } catch (RejectedExecutionException busy) {
                reject(ctx.channel(), "SANDBOX_AT_CAPACITY");
            }
        }

        private void handle(Channel channel, String command, long receivedAt) {
            JsonNode data;
            try {
                data = SessionNode.JSON.readTree(command);
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                reject(channel, "INVALID_GATEWAY_TURN");
                return;
            }
            if (!GatewayTurnProtocol.validCommand(data)) {
                reject(channel, "INVALID_GATEWAY_TURN");
                return;
            }
            boolean submit = "submit".equals(data.get("op").textValue());
            if (submit && !submitAllowed) {
                reject(channel, "GATEWAY_SCOPE_DENIED");
                return;
            }
            String id = data.get(submit ? "chatId" : "sessionId").textValue();
            try {
                var session = submit ? registry.resolve(id, owner, true) : registry.resolveRuntime(id, owner);
                var headers = new Headers();
                headers.set("X-Builder-Internal-User", namespace);
                if (!RuntimeAccess.owns(session, headers)
                        || !id.equals(submit ? session.chatId() : session.runtimeSessionId())
                        || !((IsolatedRuntimeEngine) registry.engine(session.runtimeKind())).owns(session, owner)) {
                    reject(channel, "GATEWAY_SCOPE_DENIED");
                    return;
                }
                long after;
                if (submit) {
                    JsonNode receipt;
                    try {
                        receipt = turns.submit(session, owner, data.get("turn"), receivedAt);
                    } catch (GatewayTurn.Invalid invalid) {
                        reject(channel, "INVALID_GATEWAY_TURN");
                        return;
                    } catch (IsolatedRuntimeEngine.Unavailable failed) {
                        if (!GatewayTurnProtocol.knownRejection(failed.getMessage())) throw failed;
                        reject(channel, failed.getMessage());
                        return;
                    }
                    after = receipt.path("inputEventSeq").asLong() - 1;
                    if (after < 0) throw new IllegalStateException();
                    channel.writeAndFlush(new TextWebSocketFrame(receipt.toString()))
                            .addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
                } else after = Long.parseLong(data.get("after").textValue());
                if (!channel.isActive()) return;
                var subscription = registry.eventStore().subscribe(session.sessionId(), after,
                        event -> push(channel, event));
                channel.closeFuture().addListener(done -> subscription.close());
                if (subscription instanceof GatewayPersistence.Cursor cursor)
                    cursor.completion().whenComplete((ignored, failed) -> channel.close());
            } catch (Exception failed) {
                if (failed instanceof InterruptedException) Thread.currentThread().interrupt();
                // Never turn a lost acknowledgement into a definite refusal.
                LOG.warn("gateway_ws operation={} outcome=unknown", submit ? "submit" : "subscribe");
                channel.close();
            }
        }

        private void push(Channel channel, RuntimeEvent event) {
            if (!channel.isActive() || !channel.isWritable()) {
                channel.close();
                return;
            }
            var frame = new TextWebSocketFrame(InMemoryEventStore.toControlPlaneJson(event).toString());
            channel.writeAndFlush(frame).addListener(ChannelFutureListener.CLOSE_ON_FAILURE);
        }

        @Override public void exceptionCaught(ChannelHandlerContext ctx, Throwable failure) {
            LOG.warn("gateway_ws transport=closed");
            ctx.close();
        }
    }

    private static void reject(Channel channel, String code) {
        channel.writeAndFlush(new TextWebSocketFrame(GatewayTurnProtocol.rejection(code).toString()))
                .addListener(ChannelFutureListener.CLOSE);
    }

    private static boolean denyUpgrade(Channel channel, HttpResponseStatus status) {
        channel.writeAndFlush(new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status))
                .addListener(ChannelFutureListener.CLOSE);
        return false;
    }
}
