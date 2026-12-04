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
package io.vertx.grpc.client.impl;

import io.vertx.codegen.annotations.Nullable;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Timer;

import java.time.Duration;
import java.util.EnumMap;
import java.util.concurrent.TimeUnit;

import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.internal.ContextInternal;
import io.vertx.grpc.client.GrpcClientRequest;
import io.vertx.grpc.client.GrpcClientResponse;
import io.vertx.grpc.common.*;
import io.vertx.grpc.common.impl.*;

/**
 * @author <a href="mailto:julien@julienviet.com">Julien Viet</a>
 */
public class GrpcClientRequestImpl<Req, Resp> extends GrpcWriteStreamBase<GrpcClientRequestImpl<Req, Resp>, Req> implements GrpcClientRequest<Req, Resp> {

  private final GrpcClientInvoker invoker;
  private final boolean scheduleDeadline;
  private final long maxMessagSize;
  private final GrpcMessageDecoder<Resp> messageDecoder;
  private GrpcStream stream;
  private ServiceName serviceName;
  private String methodName;
  private Promise<GrpcClientResponse<Req, Resp>> responsePromise;
  private Duration idleTimeout;
  private long timeout;
  private TimeUnit timeoutUnit;
  private Timer deadline;
  private GrpcClientResponseImpl<Req, Resp> response;
  private Handler<Void> drainHandler;
  private boolean headWritten;

  public GrpcClientRequestImpl(ContextInternal context,
                               GrpcClientInvoker invoker,
                               boolean scheduleDeadline,
                               GrpcMessageEncoder<Req> messageEncoder,
                               GrpcMessageDecoder<Resp> messageDecoder) {
    this(context, invoker, scheduleDeadline, messageEncoder, messageDecoder, Long.MAX_VALUE);
  }

  public GrpcClientRequestImpl(ContextInternal context,
                               GrpcClientInvoker invoker,
                               boolean scheduleDeadline,
                               GrpcMessageEncoder<Req> messageEncoder,
                               GrpcMessageDecoder<Resp> messageDecoder,
                               long maxMessagSize) {
    super(context, messageEncoder, maxMessagSize);

    Promise<GrpcClientResponse<Req, Resp>> promise = context().promise();

    this.invoker = invoker;
    this.scheduleDeadline = scheduleDeadline;
    this.timeout = 0L;
    this.timeoutUnit = null;
    this.maxMessagSize = maxMessagSize;
    this.responsePromise = promise;
    this.messageDecoder = messageDecoder;
  }

  @Override
  public GrpcClientRequest<Req, Resp> setWriteQueueMaxSize(int maxSize) {
    return this;
  }

  @Override
  public GrpcClientRequest<Req, Resp> drainHandler(@Nullable Handler<Void> handler) {
    GrpcStream s = stream;
    if (s != null) {
      s.drainHandler(handler);
    } else {
      drainHandler = handler;
    }
    return this;
  }

  @Override
  public boolean writeQueueFull() {
    GrpcStream s = stream;
    return s != null && s.writeQueueFull();
  }

  @Override
  public GrpcClientRequest<Req, Resp> serviceName(ServiceName serviceName) {
    this.serviceName = serviceName;
    return this;
  }

  @Override
  public GrpcClientRequest<Req, Resp> fullMethodName(String fullMethodName) {
    if (isHeadersWritten()) {
      throw new IllegalStateException("Request already sent");
    }
    int idx = fullMethodName.lastIndexOf('/');
    if (idx == -1) {
      throw new IllegalArgumentException();
    }
    this.serviceName = ServiceName.create(fullMethodName.substring(0, idx));
    this.methodName = fullMethodName.substring(idx + 1);
    return this;
  }

  @Override
  public GrpcClientRequest<Req, Resp> methodName(String methodName) {
    this.methodName = methodName;
    return this;
  }

  @Override
  public GrpcClientRequest<Req, Resp> timeout(long timeout, TimeUnit unit) {
    if (timeout < 0L) {
      throw new IllegalArgumentException("Timeout must be positive");
    }
    if (isHeadersWritten()) {
      throw new IllegalStateException("Timeout must be set before sending request headers");
    }
    String headerValue = toTimeoutHeader(timeout, unit);
    if (headerValue == null) {
      throw new IllegalArgumentException("Not a valid gRPC timeout value (" + timeout + ',' + unit + ')');
    }
    this.timeout = timeout;
    this.timeoutUnit = unit;
    return this;
  }

  @Override
  public Timer deadline() {
    return deadline;
  }

  @Override
  public GrpcClientRequest<Req, Resp> idleTimeout(long timeout) {
    if (stream != null) {
      throw new IllegalStateException("Idle timeout must be set prior stream interactions");
    }
    if (timeout < 0) {
      throw new IllegalArgumentException("Idle timeout must be >= 0");
    }
    idleTimeout = timeout == 0L ? null : Duration.ofMillis(timeout);
    return this;
  }

  @Override
  protected Future<Void> sendHead() {
    if (headWritten) {
      throw new IllegalStateException();
    }
    headWritten = true;
    return sendHeaders(format(), encoding(), headers());
  }

  private Future<Void> sendHeaders(WireFormat format, String encoding, MultiMap headers) {

    ServiceName serviceName = this.serviceName;
    String methodName = this.methodName;
    Handler<Void> drainHandler = this.drainHandler;
    if (serviceName == null) {
      throw new IllegalStateException();
    }
    if (methodName == null) {
      throw new IllegalStateException();
    }

    stream = invoker.invoke(serviceName, methodName, idleTimeout);
    stream.drainHandler(drainHandler);
    stream.handler(this::handleFrame);
    stream.endHandler(this::handleEnd);
    stream.errorHandler(this::handleError);
    stream.exceptionHandler(this::internalHandleException);

    Duration to = timeout > 0L ? Duration.of(timeout, timeoutUnit.toChronoUnit()) : null;
    if (scheduleDeadline && timeout > 0L) {
      Timer timer = context.timer(timeout, timeoutUnit);
      deadline = timer;
      timer.onSuccess(v -> {
        cancel();
      });
    }

    GrpcHeadersFrame frame = new DefaultGrpcHeadersFrame(format, encoding, headers, to);
    Future<Void> result = stream.write(frame);

    // If we have been observed full while waiting for the stream, we should signal it
    if (drainHandler != null) {
      context.dispatch(null, drainHandler);
    }

    return result;
  }

  @Override
  protected Future<Void> sendEnd() {
    if (stream == null) {
      WireFormat wireFormat = format();
      if (wireFormat == null) {
        wireFormat = WireFormat.PROTOBUF;
        format(WireFormat.PROTOBUF);
      }
      sendHeaders(wireFormat, encoding(), null);
    }
    return stream.end(DefaultGrpcHalfCloseFrame.INSTANCE);
  }

  @Override
  protected Future<Void> sendMessage(GrpcMessage message) {
    if (!headWritten) {
      sendHead();
    }
    return stream.write(new DefaultGrpcMessageFrame(message));
  }

  void cancelTimeout() {
    Timer timer = deadline;
    if (timer != null && timer.cancel()) {
      deadline = null;
    }
  }

  @Override public Future<GrpcClientResponse<Req, Resp>> response() {
    return responsePromise.future();
  }

  @Override
  protected Future<Void> sendCancel() {
    GrpcStream s = stream;
    if (s != null) {
      return s.fail(GrpcError.CANCELLED);
    } else {
      handleError(GrpcError.CANCELLED);
      return Future.succeededFuture();
    }
  }

  @Override
  public HttpConnection connection() {
    return null;
  }

  private static final EnumMap<TimeUnit, Character> GRPC_TIMEOUT_UNIT_SUFFIXES = new EnumMap<>(TimeUnit.class);

  static {
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.NANOSECONDS, 'n');
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.MICROSECONDS, 'u');
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.MILLISECONDS, 'm');
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.SECONDS, 'S');
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.MINUTES, 'M');
    GRPC_TIMEOUT_UNIT_SUFFIXES.put(TimeUnit.HOURS, 'H');
  }

  private static final TimeUnit[] GRPC_TIMEOUT_UNITS = {
    TimeUnit.NANOSECONDS,
    TimeUnit.MICROSECONDS,
    TimeUnit.MILLISECONDS,
    TimeUnit.SECONDS,
    TimeUnit.MINUTES,
    TimeUnit.HOURS,
  };

  /**
   * Compute timeout header, returns {@code null} when the timeout value is not valid.
   *
   * @param timeout the timeout
   * @param timeoutUnit the timeout unit
   * @return the grpc-timeout header value, e.g. 1M (1 minute)
   */
  public static String toTimeoutHeader(long timeout, TimeUnit timeoutUnit) {
    for (TimeUnit grpcTimeoutUnit : GRPC_TIMEOUT_UNITS) {
      String res = toTimeoutHeader(timeout, timeoutUnit, grpcTimeoutUnit);
      if (res != null) {
        return res;
      }
    }
    return null;
  }

  private static String toTimeoutHeader(long timeout, TimeUnit srcUnit, TimeUnit grpcTimeoutUnit) {
    long v = grpcTimeoutUnit.convert(timeout, srcUnit);
    if (v < 1_000_000_00) {
      return Long.toString(v) + GRPC_TIMEOUT_UNIT_SUFFIXES.get(grpcTimeoutUnit);
    }
    return null;
  }

  private void handleFrame(GrpcFrame frame) {
    switch (frame.type()) {
      case HEADERS:
        handleHeadersFrame((GrpcHeadersFrame) frame);
        break;
      case MESSAGE:
        handleMessageFrame((GrpcMessageFrame) frame);
        break;
      case HALF_CLOSE:
        handleTrailersFrame((GrpcTrailersFrame) frame);
        break;
      default:
        //
        break;
    }
  }

  private void handleHeadersFrame(GrpcHeadersFrame frame) {
    WireFormat format = frame.format();

    if (!Utils.isSupportedEncoding(frame.encoding())) {
      // Spec: the client fails the call with INTERNAL
      // https://github.com/grpc/grpc/blob/master/doc/compression.md#test-cases
      String msg = "grpc-encoding " + frame.encoding() + " is not supported, supported: " + Utils.IDENTITY + ", " + Utils.GZIP;
      handleTrailersFrame(new DefaultGrpcTrailersFrame(GrpcStatus.INTERNAL, msg, frame.metadata()));
      handleEnd(null);
      cancel();
      return;
    }

    response = new GrpcClientResponseImpl<>(context(), GrpcClientRequestImpl.this,
      stream, format, frame.encoding(), maxMessagSize, messageDecoder);

    response.invalidMessageHandler(invalidMsg -> {
      if (invalidMsg instanceof InvalidCompressedFlagException) {
        // Spec: the client fails the call with INTERNAL
        // https://github.com/grpc/grpc/blob/master/doc/compression.md#test-cases
        // Reported as trailers so status() and statusMessage() show it, then the stream is reset.
        handleTrailersFrame(new DefaultGrpcTrailersFrame(GrpcStatus.INTERNAL, invalidMsg.getMessage(), MultiMap.caseInsensitiveMultiMap()));
        handleEnd(null);
        cancel();
      } else {
        cancel();
        response.tryFail(invalidMsg);
      }
    });

    response.handleHeaders(frame.metadata());

    responsePromise.tryComplete(response);
  }

  private void handleMessageFrame(GrpcMessageFrame frame) {
    GrpcClientResponseImpl<Req, Resp> r = response;
    if (r != null) {
      r.handleMessage(frame.message());
    }
  }

  private void handleTrailersFrame(GrpcTrailersFrame frame) {
    if (response == null) {
      response = new GrpcClientResponseImpl<>(context(), GrpcClientRequestImpl.this, stream, WireFormat.PROTOBUF,
        null, maxMessagSize, messageDecoder);
      response.handleHeaders(frame.metadata());
      response.handleTrailers(frame.status(), frame.statusMessage(), HttpHeaders.headers());
      responsePromise.tryComplete(response);
    } else {
      response.handleTrailers(frame.status(), frame.statusMessage(), frame.metadata());
    }
  }

  private void handleEnd(Void v) {
    GrpcClientResponseImpl<Req, Resp> r2 = response;
    if (r2 != null) {
      r2.handleEnd();
    }
  }

  private void internalHandleException(Throwable err) {
    handleException(err);
    if (!responsePromise.tryFail(err)) {
      GrpcClientResponseImpl<Req, Resp> resp = response;
      if (resp != null) {
        resp.handleException(err);
      }
    }
  }

  public void handleError(GrpcError error) {
    super.handleError(error);
    if (!responsePromise.tryFail(new GrpcErrorException(error))) {
      GrpcClientResponseImpl<Req, Resp> resp = response;
      if (resp != null) {
        resp.handleError(error);
      }
    }
  }
}
