/*
 * Copyright (c) 2011-2022 Contributors to the Eclipse Foundation
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0, or the Apache License, Version 2.0
 * which is available at https://www.apache.org/licenses/LICENSE-2.0.
 *
 * SPDX-License-Identifier: EPL-2.0 OR Apache-2.0
 */
package io.vertx.grpcio.client.tests;

import io.grpc.*;
import io.grpc.stub.ClientCallStreamObserver;
import io.grpc.stub.ClientCalls;
import io.grpc.stub.ClientResponseObserver;
import io.grpc.stub.StreamObserver;
import io.vertx.core.Handler;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.unit.Async;
import io.vertx.ext.unit.TestContext;
import io.vertx.grpc.common.GrpcHeaderNames;
import io.vertx.grpc.common.tests.TestConstants;
import io.vertx.grpcio.client.GrpcIoClient;
import io.vertx.grpcio.client.GrpcIoClientChannel;
import io.vertx.grpcio.common.impl.Utils;
import io.vertx.grpc.client.tests.ClientTest;
import io.vertx.grpc.common.tests.*;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.Assert.fail;

/**
 * @author <a href="mailto:julien@julienviet.com">Julien Viet</a>
 */
public class ClientBridgeTest extends ClientTest {

  protected void testUnary(TestContext should, String requestEncoding, String responseEncoding) throws IOException {

    super.testUnary(should, requestEncoding, responseEncoding);


    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel).withCompression(requestEncoding);
    Reply reply = stub.unary(Request.newBuilder().setName("Julien").build());
    // Todo : assert response encoding
    should.assertEquals("Hello Julien", reply.getMessage());
  }

  @Test
  public void testUnaryInterceptor(TestContext should) throws IOException {

    super.testUnary(should, "identity", "identity");

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    AtomicInteger status = new AtomicInteger();

    Channel ch = ClientInterceptors.intercept(channel, new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        should.assertEquals(0, status.getAndIncrement());
        return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
          @Override
          public void start(Listener<RespT> responseListener, Metadata headers) {
            should.assertEquals(1, status.getAndIncrement());
            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
              @Override
              public void onClose(Status st, Metadata trailers) {
                should.assertEquals(2, status.getAndIncrement());
                super.onClose(st, trailers);
              }
            }, headers);
          }
        };
      }
    });

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(ch).withCompression("identity");
    Reply reply = stub.unary(Request.newBuilder().setName("Julien").build());

    should.assertEquals(3, status.getAndIncrement());
  }

  @Override
  public void testServerStreaming(TestContext should) throws IOException {

    super.testServerStreaming(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    List<String> items = new ArrayList<>();
    stub.source(Empty.newBuilder().build()).forEachRemaining(item -> items.add(item.getMessage()));
    List<String> expected = IntStream.rangeClosed(0, NUM_ITEMS - 1).mapToObj(val -> "the-value-" + val).collect(Collectors.toList());
    should.assertEquals(expected, items);
  }

  @Override
  public void testServerStreamingBackPressure(TestContext should) throws IOException {

    super.testServerStreamingBackPressure(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    Iterator<Reply> source = stub.source(Empty.newBuilder().build());
    while (true) {
      while (batchQueue.size() == 0) {
        try {
          Thread.sleep(10);
        } catch (InterruptedException e) {
        }
      }
      int toRead = batchQueue.poll();
      if (toRead >= 0) {
        while (toRead-- > 0) {
          should.assertTrue(source.hasNext());
          Reply item = source.next();
        }
      } else {
        should.assertFalse(source.hasNext());
        break;
      }
    }
  }

  @Override
  public void testClientStreaming(TestContext should) throws Exception {

    super.testClientStreaming(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);

    Async test = should.async();
    StreamObserver<Request> items = stub.sink(new StreamObserver<>() {
      @Override
      public void onNext(Empty value) {
      }
      @Override
      public void onError(Throwable t) {
        should.fail(t);
      }
      @Override
      public void onCompleted() {
        test.complete();
      }
    });
    for (int i = 0; i < NUM_ITEMS; i++) {
      items.onNext(Request.newBuilder().setName("the-value-" + i).build());
      Thread.sleep(10);
    }
    items.onCompleted();
  }

  @Override
  public void testClientStreamingBackPressure(TestContext should) throws Exception {

    super.testClientStreamingBackPressure(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);
    Async done = should.async();
    stub.sink(new ClientResponseObserver<Reply, Empty>() {
      int batchCount = 0;
      @Override
      public void beforeStart(ClientCallStreamObserver<Reply> requestStream) {
        requestStream.setOnReadyHandler(() -> {
          if (batchCount < NUM_BATCHES) {
            int written = 0;
            while (requestStream.isReady()) {
              written++;
              requestStream.onNext(Reply.newBuilder().setMessage("the-value-" + batchCount).build());
            }
            batchCount++;
            batchQueue.add(written);
          } else {
            requestStream.onCompleted();
          }
        });
      }
      @Override
      public void onNext(Empty value) {
      }
      @Override
      public void onError(Throwable t) {
        should.fail(t);
      }
      @Override
      public void onCompleted() {
        done.complete();
      }
    });
  }

  @Override
  public void testClientStreamingCompletedBeforeHalfClose(TestContext should) throws Exception {

    super.testClientStreamingCompletedBeforeHalfClose(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);

    Async test = should.async();
    StreamObserver<Request> items = stub.sink(new StreamObserver<Empty>() {
      @Override
      public void onNext(Empty value) {
        should.fail();
      }
      @Override
      public void onError(Throwable t) {
        should.assertEquals(StatusRuntimeException.class, t.getClass());
        StatusRuntimeException err = (StatusRuntimeException) t;
        should.assertEquals(Status.CANCELLED.getCode(), err.getStatus().getCode());
        test.complete();
      }
      @Override
      public void onCompleted() {
        should.fail();
      }
    });
    items.onNext(Request.newBuilder().setName("the-value").build());
  }

  @Override
  public void testBidiStreaming(TestContext should) throws Exception {

    super.testBidiStreaming(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);

    Async test = should.async();
    List<String> items = new ArrayList<>();
    StreamObserver<Request> writer = stub.pipe(new StreamObserver<Reply>() {
      @Override
      public void onNext(Reply item) {
        items.add(item.getMessage());
      }
      @Override
      public void onError(Throwable t) {
        should.fail(t);
      }
      @Override
      public void onCompleted() {
        test.complete();
      }
    });
    for (int i = 0; i < NUM_ITEMS; i++) {
      writer.onNext(Request.newBuilder().setName("the-value-" + i).build());
      Thread.sleep(10);
    }
    writer.onCompleted();
    test.awaitSuccess(20_000);
    List<String> expected = IntStream.rangeClosed(0, NUM_ITEMS - 1).mapToObj(val -> "the-value-" + val).collect(Collectors.toList());
    should.assertEquals(expected, items);
  }

  @Test
  public void testBidiStreamingCompletedBeforeHalfClose(TestContext should) throws Exception {

    super.testBidiStreamingCompletedBeforeHalfClose(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);

    Async test = should.async();
    StreamObserver<Request> writer = stub.pipe(new StreamObserver<Reply>() {
      @Override
      public void onNext(Reply item) {
        should.fail();
      }
      @Override
      public void onError(Throwable t) {
        should.fail(t);
      }
      @Override
      public void onCompleted() {
        test.complete();
      }
    });
    writer.onNext(Request.newBuilder().setName("the-value").build());
  }

  @Override
  public void testStatus(TestContext should) throws IOException {

    super.testStatus(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    Request request = Request.newBuilder().setName("Julien").build();
    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    try {
      stub.unary(request);
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.UNAVAILABLE.getCode(), e.getStatus().getCode());
      should.assertEquals("~Greeter temporarily unavailable...~", e.getStatus().getDescription());
    }
  }

  @Override
  public void testFail(TestContext should) throws Exception {
    super.testFail(should);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);
    Async latch = should.async();
    StreamObserver<Request> sink = stub.pipe(new StreamObserver<Reply>() {
      int count = 0;
      @Override
      public void onNext(Reply value) {
        if (count++ == 0) {
          latch.complete();
        }
      }
      @Override
      public void onError(Throwable t) {
      }
      @Override
      public void onCompleted() {
      }
    });
    sink.onNext(Request.newBuilder().setName("item").build());
    latch.awaitSuccess(20_000);
    ((ClientCallStreamObserver<?>) sink).cancel("cancelled", new Exception());
  }

  @Test
  public void testMetadata(TestContext should) throws Exception {
    List<String> steps = testMetadata(should, Status.OK);
    should.assertEquals(Arrays.asList("intercept_call", "unary", "send_headers", "close", "on_headers", "on_close"), steps);
  }

  @Test
  public void testMetadataTrailersOnly(TestContext should) throws Exception {
    List<String> steps = testMetadata(should, Status.CANCELLED);
    should.assertEquals(Arrays.asList("intercept_call", "unary", "close", "on_headers", "on_close"), steps);
  }

  public List<String> testMetadata(TestContext should, Status status) throws Exception {

    List<String> steps = super.testMetadata(should, status);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    ClientInterceptor interceptor = new ClientInterceptor() {
      @Override
      public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(MethodDescriptor<ReqT, RespT> method, CallOptions callOptions, Channel next) {
        return new ForwardingClientCall.SimpleForwardingClientCall<ReqT, RespT>(next.newCall(method, callOptions)) {
          @Override
          public void start(Listener<RespT> responseListener, Metadata headers) {
            headers.put(Metadata.Key.of("custom_request_header", io.grpc.Metadata.ASCII_STRING_MARSHALLER), "custom_request_header_value");
            headers.put(Metadata.Key.of("custom_request_header-bin", Metadata.BINARY_BYTE_MARSHALLER), new byte[] { 0,1,2 });
            headers.put(Metadata.Key.of("grpc-custom_request_header", io.grpc.Metadata.ASCII_STRING_MARSHALLER), "grpc-custom_request_header_value");
            headers.put(Metadata.Key.of("grpc-custom_request_header-bin", Metadata.BINARY_BYTE_MARSHALLER), new byte[] { 2,1,0 });
            super.start(new ForwardingClientCallListener.SimpleForwardingClientCallListener<RespT>(responseListener) {
              @Override
              public void onHeaders(Metadata headers) {
                steps.add("on_headers");
                if (status == Status.OK) {
                  should.assertEquals("custom_response_header_value", headers.get(Metadata.Key.of("custom_response_header", Metadata.ASCII_STRING_MARSHALLER)));
                  assertEquals(should, new byte[] { 0,1,2 }, headers.get(Metadata.Key.of("custom_response_header-bin", Metadata.BINARY_BYTE_MARSHALLER)));
                  should.assertEquals("grpc-custom_response_header_value", headers.get(Metadata.Key.of("grpc-custom_response_header", Metadata.ASCII_STRING_MARSHALLER)));
                  assertEquals(should, new byte[] { 2,1,0 }, headers.get(Metadata.Key.of("grpc-custom_response_header-bin", Metadata.BINARY_BYTE_MARSHALLER)));
                }
                super.onHeaders(headers);
              }
              @Override
              public void onClose(Status status, Metadata trailers) {
                steps.add("on_close");
                should.assertEquals("custom_response_trailer_value", trailers.get(Metadata.Key.of("custom_response_trailer", Metadata.ASCII_STRING_MARSHALLER)));
                assertEquals(should, new byte[] { 0,1,2 }, trailers.get(Metadata.Key.of("custom_response_trailer-bin", Metadata.BINARY_BYTE_MARSHALLER)));
                should.assertEquals("grpc-custom_response_trailer_value", trailers.get(Metadata.Key.of("grpc-custom_response_trailer", Metadata.ASCII_STRING_MARSHALLER)));
                assertEquals(should, new byte[] { 2,1,0 }, trailers.get(Metadata.Key.of("grpc-custom_response_trailer-bin", Metadata.BINARY_BYTE_MARSHALLER)));
                super.onClose(status, trailers);
              }
            }, headers);
          }
        };
      }
    };

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(ClientInterceptors.intercept(channel, interceptor));
    Request request = Request.newBuilder().setName("Julien").build();
    try {
      Reply res = stub.unary(request);
      should.assertEquals("Hello Julien", res.getMessage());
      should.assertEquals(Status.OK, status);
    } catch (StatusRuntimeException e) {
      should.assertEquals(status, e.getStatus());
    }

    return steps;
  }

  @Test
  public void testGrpcConnectError(TestContext should) throws Exception {

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    Request request = Request.newBuilder().setName("Julien").build();
    try {
      stub.unary(request);
      fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
    }
  }

  @Test
  public void testGrpcRequestNetworkError(TestContext should) throws Exception {
    testGrpcNetworkError(should, 0);
  }

  @Test
  public void testGrpcResponseNetworkError(TestContext should) throws Exception {
    testGrpcNetworkError(should, 1);
  }

  private void testGrpcNetworkError(TestContext should, int numberOfMessages) throws Exception {

    Async listenLatch = should.async();
    NetServer proxyServer = vertx.createNetServer();
    NetClient proxyClient = vertx.createNetClient();
    proxyServer.connectHandler(inbound -> {
      inbound.pause();
      proxyClient.connect(port, "localhost")
        .onComplete(ar -> {
          inbound.resume();
          if (ar.succeeded()) {
            NetSocket outbound = ar.result();
            inbound.handler(outbound::write);
            outbound.handler(inbound::write);
            inbound.closeHandler(err -> outbound.close());
            outbound.closeHandler(err -> inbound.close());
          } else {
            inbound.close();
          }
        });
    }).listen(port + 1, "localhost").onComplete(should.asyncAssertSuccess(v -> listenLatch.countDown()));
    listenLatch.awaitSuccess(20_000);

    CountDownLatch latch = new CountDownLatch(1);
    TestServiceGrpc.TestServiceImplBase called = new TestServiceGrpc.TestServiceImplBase() {
      @Override
      public void source(Empty request, StreamObserver<Reply> responseObserver) {
        latch.countDown();
        for (int i = 0;i < numberOfMessages;i++) {
          responseObserver.onNext(Reply.newBuilder().build());
        }
      }
    };
    startServer(called);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port + 1, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    try {
      Iterator<Reply> it = stub.source(Empty.getDefaultInstance());
      latch.await(20, TimeUnit.SECONDS);
      for (int i = 0;i < numberOfMessages;i++) {
        it.next();
      }
      proxyServer.close();
      it.next();
      fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.UNKNOWN, e.getStatus().getCode());
    }
  }

  @Test
  public void testGrpcResponseHttpReset(TestContext should) {
    testGrpcResponseHttpError(should, req -> {
      req.endHandler(v -> {
        req.response().reset(0x07); // REFUSED_STREAM
      });
    }, Status.Code.UNAVAILABLE);
  }

  @Test
  public void testGrpcResponseInvalidHttpCode(TestContext should) {
    testGrpcResponseHttpError(should, req -> {
      req.endHandler(v -> {
        req.response().putHeader(GrpcHeaderNames.GRPC_STATUS, "0").setStatusCode(500).end();
      });
    }, Status.Code.UNKNOWN);
  }

  @Test
  public void testGrpcResponseInvalidHttpCode__(TestContext should) {
    testGrpcResponseHttpError(should, req -> {
      req.endHandler(v -> {
        req.response().putHeader(GrpcHeaderNames.GRPC_STATUS, "0").setStatusCode(500).end();
      });
    }, Status.Code.UNKNOWN);
  }

  private void testGrpcResponseHttpError(TestContext should, Handler<HttpServerRequest> handler, Status.Code expectedStatus) {

    Async listenLatch = should.async();
    HttpServer server = vertx.createHttpServer();
    server
      .requestHandler(handler)
      .listen(port, "localhost")
      .onComplete(should.asyncAssertSuccess(v -> listenLatch.countDown()));
    listenLatch.awaitSuccess(20_000);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    Request request = Request.newBuilder().setName("Julien").build();
    try {
      stub.unary(request);
      fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(expectedStatus, e.getStatus().getCode());
    }
  }

  @Test
  public void testTimeoutOnClient(TestContext should) throws Exception {
    testTimeoutOnClient(should, stub -> {
      Request request = Request.newBuilder().setName("Julien").build();
      stub
        .withDeadlineAfter(2, TimeUnit.SECONDS)
        .unary(request);
    });
  }

  @Test
  public void testTimeoutOnClientPropagation(TestContext should) throws Exception {
    testTimeoutOnClient(should, stub -> {
      Context current = Context.current();
      Context.CancellableContext ctx = current.withDeadlineAfter(2, TimeUnit.SECONDS, Executors.newSingleThreadScheduledExecutor());
      try {
        ctx.call(() -> {
          Request request = Request.newBuilder().setName("Julien").build();
          stub
            .withDeadlineAfter(2, TimeUnit.SECONDS)
            .unary(request);
          return null;
        });
      } catch (Exception e) {
        if (e instanceof RuntimeException) {
          throw (RuntimeException)e;
        } else {
          should.fail();
        }
      }
    });
  }

  public void testTimeoutOnClient(TestContext should, Consumer<TestServiceGrpc.TestServiceBlockingStub> c) throws Exception {
    super.testTimeoutOnClient(should);
    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));
    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    try {
      c.accept(stub);
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.DEADLINE_EXCEEDED, e.getStatus().getCode());
    }
  }

  @Test
  public void testTimeoutPropagationToServer(TestContext should) throws Exception {
    CompletableFuture<Long> cf = new CompletableFuture<>();
    super.testTimeoutPropagationToServer(cf);
    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));
    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    try {
      Request request = Request.newBuilder().setName("Julien").build();
      stub
        .withDeadlineAfter(2, TimeUnit.SECONDS)
        .unary(request);
    } catch (StatusRuntimeException e) {
      e.printStackTrace();
      should.assertEquals(Status.Code.CANCELLED, e.getStatus().getCode());
    }
  }

  @Test
  public void testJsonMessageFormat(TestContext should) throws Exception {

    super.testJsonMessageFormat(should, "application/grpc");

    MethodDescriptor<Request, Reply> unary =
      MethodDescriptor.newBuilder(
          Utils.<Request>marshallerFor(Request::newBuilder),
          Utils.<Reply>marshallerFor(Reply::newBuilder))
        .setFullMethodName(
          MethodDescriptor.generateFullMethodName(TestConstants.TEST_SERVICE.fullyQualifiedName(), "SayHello"))
        .setType(MethodDescriptor.MethodType.UNARY)
        .build();

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    ClientCall<Request, Reply> call = channel.newCall(unary, CallOptions.DEFAULT);
    Reply response = ClientCalls.blockingUnaryCall(call, Request.newBuilder().setName("Julien").build());
    should.assertEquals("Hello Julien", response.getMessage());
  }

  @Test
  public void testHttpInvalidStatusCode() throws Exception {
    super.testHttpInvalidStatusCode(401);

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceBlockingStub stub = TestServiceGrpc.newBlockingStub(channel);
    Iterator<Reply> reply = stub.source(Empty.getDefaultInstance());
    try {
      reply.hasNext();
      fail();
    } catch (StatusRuntimeException expected) {
      Assert.assertEquals(Status.UNAUTHENTICATED, expected.getStatus());
    }
  }

  @Override
  public void testServerCancellationReset(TestContext should) {
    super.testServerCancellationReset(should);
    Async test = should.async();

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    TestServiceGrpc.TestServiceStub stub = TestServiceGrpc.newStub(channel);
     StreamObserver<Request> sink = stub.pipe(new StreamObserver<Reply>() {
      @Override
      public void onNext(Reply value) {
      }
      @Override
      public void onError(Throwable t) {
        should.assertEquals(StatusRuntimeException.class, t.getClass());
        StatusRuntimeException sre = (StatusRuntimeException)t;
        should.assertEquals(Status.Code.CANCELLED, sre.getStatus().getCode());
        test.complete();
      }
      @Override
      public void onCompleted() {
      }
    });
    sink.onNext(Request.newBuilder().setName("item").build());
  }

  private static final Metadata.Key<String> AUTHORIZATION = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER);

  private ServerBuilder<?> serverExpectingToken(TestContext should, AtomicInteger calls) {
    return ServerBuilder.forPort(port).intercept(new ServerInterceptor() {
      @Override
      public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers, ServerCallHandler<ReqT, RespT> next) {
        calls.incrementAndGet();
        should.assertEquals("Bearer the-token", headers.get(AUTHORIZATION));
        return next.startCall(call, headers);
      }
    });
  }

  private static Metadata tokenHeaders() {
    Metadata headers = new Metadata();
    headers.put(AUTHORIZATION, "Bearer the-token");
    return headers;
  }

  @Test
  public void testCallCredentials(TestContext should) throws Exception {
    testUnaryCallCredentials(should, false);
  }

  @Test
  public void testCallCredentialsFailure(TestContext should) throws Exception {
    testUnaryCallCredentials(should, true);
  }

  private void testUnaryCallCredentials(TestContext should, boolean fail) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    startServer(new TestServiceGrpc.TestServiceImplBase() {
      @Override
      public void unary(Request request, StreamObserver<Reply> responseObserver) {
        responseObserver.onNext(Reply.newBuilder().setMessage("Hello " + request.getName()).build());
        responseObserver.onCompleted();
      }
    }, serverExpectingToken(should, calls));

    CallCredentials credentials = new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
        should.assertEquals("localhost:" + port, requestInfo.getAuthority());
        should.assertEquals(SecurityLevel.NONE, requestInfo.getSecurityLevel());
        should.assertEquals("Unary", requestInfo.getMethodDescriptor().getBareMethodName());
        appExecutor.execute(() -> {
          if (fail) {
            applier.fail(Status.UNAUTHENTICATED.withDescription("no token"));
          } else {
            applier.apply(tokenHeaders());
          }
        });
      }
    };

    try {
      Reply reply = unaryWithCredentials(credentials);
      should.assertFalse(fail);
      should.assertEquals("Hello Julien", reply.getMessage());
    } catch (StatusRuntimeException e) {
      should.assertTrue(fail);
      should.assertEquals(Status.Code.UNAUTHENTICATED, e.getStatus().getCode());
      should.assertEquals("no token", e.getStatus().getDescription());
    }
    should.assertEquals(fail ? 0 : 1, calls.get());
  }

  private Reply unaryWithCredentials(CallCredentials credentials) {
    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));
    return TestServiceGrpc.newBlockingStub(channel)
      .withCallCredentials(credentials)
      .unary(Request.newBuilder().setName("Julien").build());
  }

  @Test
  public void testCallCredentialsFailureStatusIsNotReportedAsUnavailable(TestContext should) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    startServer(new TestServiceGrpc.TestServiceImplBase() {
    }, serverExpectingToken(should, calls));

    // Neither the status used for connection failures nor the one used when credentials throw
    CallCredentials failing = new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
        applier.fail(Status.PERMISSION_DENIED.withDescription("not allowed"));
      }
    };
    try {
      unaryWithCredentials(failing);
      should.fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.PERMISSION_DENIED, e.getStatus().getCode());
      should.assertEquals("not allowed", e.getStatus().getDescription());
    }
    should.assertEquals(0, calls.get());
  }

  @Test
  public void testCallCredentialsWithConnectionFailure(TestContext should) {
    // No server is started
    CallCredentials credentials = new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
        applier.apply(tokenHeaders());
      }
    };
    try {
      unaryWithCredentials(credentials);
      should.fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.UNAVAILABLE, e.getStatus().getCode());
    }
  }

  @Test
  public void testCallCredentialsThrowing(TestContext should) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    startServer(new TestServiceGrpc.TestServiceImplBase() {
    }, serverExpectingToken(should, calls));

    CallCredentials throwing = new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
        throw new IllegalStateException("broken");
      }
    };
    try {
      unaryWithCredentials(throwing);
      should.fail();
    } catch (StatusRuntimeException e) {
      should.assertEquals(Status.Code.UNAUTHENTICATED, e.getStatus().getCode());
      should.assertEquals("broken", e.getStatus().getCause().getMessage());
    }
    should.assertEquals(0, calls.get());
  }

  @Test
  public void testCallCredentialsAppliedLaterOnWorker(TestContext should) throws Exception {
    List<String> expected = IntStream.range(0, NUM_ITEMS).mapToObj(val -> "the-value-" + val).collect(Collectors.toList());
    AtomicInteger calls = new AtomicInteger();
    startServer(new TestServiceGrpc.TestServiceImplBase() {
      @Override
      public StreamObserver<Request> sink(StreamObserver<Empty> responseObserver) {
        return new StreamObserver<Request>() {
          final List<String> items = new ArrayList<>();
          @Override
          public void onNext(Request item) {
            items.add(item.getName());
          }
          @Override
          public void onError(Throwable t) {
            should.fail(t);
          }
          @Override
          public void onCompleted() {
            should.assertEquals(expected, items);
            responseObserver.onNext(Empty.getDefaultInstance());
            responseObserver.onCompleted();
          }
        };
      }
    }, serverExpectingToken(should, calls));

    client = GrpcIoClient.client(vertx);
    GrpcIoClientChannel channel = new GrpcIoClientChannel(client, SocketAddress.inetSocketAddress(port, "localhost"));

    CallCredentials slow = new CallCredentials() {
      @Override
      public void applyRequestMetadata(RequestInfo requestInfo, Executor appExecutor, MetadataApplier applier) {
        appExecutor.execute(() -> {
          // A token fetch that blocks, it must not run on the event loop
          should.assertFalse(io.vertx.core.Context.isOnEventLoopThread());
          try {
            Thread.sleep(100);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          applier.apply(tokenHeaders());
        });
      }
    };

    Async test = should.async();
    StreamObserver<Request> items = TestServiceGrpc.newStub(channel).withCallCredentials(slow).sink(new StreamObserver<>() {
      @Override
      public void onNext(Empty value) {
      }
      @Override
      public void onError(Throwable t) {
        should.fail(t);
      }
      @Override
      public void onCompleted() {
        should.assertEquals(1, calls.get());
        test.complete();
      }
    });
    // Sent before the credentials are applied
    for (String item : expected) {
      items.onNext(Request.newBuilder().setName(item).build());
    }
    items.onCompleted();
  }
}
