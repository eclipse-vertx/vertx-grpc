package io.vertx.grpcio.client;

import io.grpc.Attributes;
import io.grpc.CallCredentials;
import io.grpc.CallOptions;
import io.grpc.ClientCall;
import io.grpc.MethodDescriptor;
import io.grpc.Compressor;
import io.grpc.Decompressor;
import io.grpc.DecompressorRegistry;
import io.grpc.Deadline;
import io.grpc.Metadata;
import io.grpc.SecurityLevel;
import io.grpc.Status;
import io.grpc.StatusException;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.internal.ContextInternal;
import io.vertx.grpc.client.GrpcClientRequest;
import io.vertx.grpc.client.GrpcClientRequestProvider;
import io.vertx.grpc.client.GrpcClientResponse;
import io.vertx.grpc.common.GrpcErrorException;
import io.vertx.grpc.client.impl.GrpcClientRequestImpl;
import io.vertx.grpc.common.ServiceMethod;
import io.vertx.grpc.common.WireFormat;
import io.vertx.grpc.common.impl.*;
import io.vertx.grpcio.common.impl.BridgeMessageDecoder;
import io.vertx.grpcio.common.impl.BridgeMessageEncoder;
import io.vertx.grpcio.common.impl.ReadStreamAdapter;
import io.vertx.grpcio.common.impl.WriteStreamAdapter;

import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

class VertxClientCall<RequestT, ResponseT> extends ClientCall<RequestT, ResponseT> {

  private final GrpcClientRequestProvider client;
  private final ServiceMethod<ResponseT, RequestT> serviceMethod;
  private final Executor exec;
  private final MethodDescriptor<RequestT, ResponseT> methodDescriptor;
  private final CallOptions callOptions;
  private final String authority;
  private final String encoding;
  private final Compressor compressor;
  private final Deadline deadline;
  private Future<GrpcClientRequest<RequestT, ResponseT>> fut;
  private Listener<ResponseT> listener;
  private WriteStreamAdapter<RequestT> writeAdapter;
  private ReadStreamAdapter<ResponseT> readAdapter;
  private GrpcClientRequest<RequestT, ResponseT> request;
  private GrpcClientResponse<RequestT, ResponseT> grpcResponse;

  VertxClientCall(GrpcClientRequestProvider client,
                  ServiceMethod<ResponseT, RequestT> serviceMethod,
                  Executor exec,
                  MethodDescriptor<RequestT, ResponseT> methodDescriptor,
                  CallOptions callOptions,
                  String authority,
                  String encoding,
                  Compressor compressor,
                  Deadline deadline) {
    this.client = client;
    this.serviceMethod = serviceMethod;
    this.exec = exec;
    this.methodDescriptor = methodDescriptor;
    this.callOptions = callOptions;
    this.authority = authority;
    this.encoding = encoding;
    this.compressor = compressor;
    this.deadline = deadline;
    writeAdapter = new WriteStreamAdapter<RequestT>() {
      @Override
      protected void handleReady() {
        listener.onReady();
      }
    };
    readAdapter = new ReadStreamAdapter<ResponseT>() {
      @Override
      protected void handleMessage(ResponseT msg) {
        if (exec == null) {
          listener.onMessage(msg);
        } else {
          exec.execute(() -> listener.onMessage(msg));
        }
      }
    };
  }

  @Override
  public boolean isReady() {
    return writeAdapter.isReady();
  }

  @Override
  public void start(Listener<ResponseT> responseListener, Metadata headers) {
    listener = responseListener;
    fut = client.request(serviceMethod);
    CallCredentials credentials = callOptions.getCredentials();
    if (credentials != null) {
      fut = fut.compose(req -> applyCredentials(credentials, req, headers));
    }
    fut.onComplete(ar1 -> {
      if (ar1.succeeded()) {
        request = ar1.result();
        io.vertx.grpcio.common.impl.Utils.writeMetadata(headers, request.headers());
        ScheduledFuture<?> sf;
        if (deadline != null) {
          long timeout = deadline.timeRemaining(TimeUnit.MILLISECONDS);
          request.timeout(timeout, TimeUnit.MILLISECONDS);
          sf = deadline.runOnExpiration(() -> request.cancel(), new VertxScheduledExecutorService(((GrpcClientRequestImpl)request).context()));
        } else {
          sf = null;
        }
        if (encoding != null) {
          request.encoding(encoding);
        }
        Future<GrpcClientResponse<RequestT, ResponseT>> responseFuture = request.response();
        responseFuture.onComplete(ar2 -> {
          if (ar2.succeeded()) {

            grpcResponse = ar2.result();

            boolean trailersOnly = grpcResponse.status() != null;

            if (sf != null) {
              grpcResponse.end().onComplete(ar -> {
                sf.cancel(false);
              });
            }

            String respEncoding = grpcResponse.encoding();
            Decompressor decompressor = DecompressorRegistry.getDefaultInstance().lookupDecompressor(respEncoding);

            BridgeMessageDecoder<ResponseT> decoder = new BridgeMessageDecoder<>(methodDescriptor.getResponseMarshaller(), decompressor);

            Metadata responseHeaders = io.vertx.grpcio.common.impl.Utils.readMetadata(grpcResponse.headers());
            if (exec == null) {
              responseListener.onHeaders(responseHeaders);
            } else {
              exec.execute(() -> {
                responseListener.onHeaders(responseHeaders);
              });
            }
            readAdapter.init(grpcResponse, decoder);
            grpcResponse.end().onComplete(ar -> {
              if (deadline != null && deadline.isExpired()) {
                doClose(Status.DEADLINE_EXCEEDED.withDescription("Deadline exceeded"), new Metadata());
                return;
              }
              Status status;
              Metadata trailers;
              if (grpcResponse.status() != null) {
                status = Status.fromCodeValue(grpcResponse.status().code);
                if (grpcResponse.statusMessage() != null) {
                  status = status.withDescription(grpcResponse.statusMessage());
                }
                trailers = io.vertx.grpcio.common.impl.Utils.readMetadata(trailersOnly ? grpcResponse.headers() : grpcResponse.trailers());
              } else {
                status = Status.fromThrowable(ar.cause());
                trailers = new Metadata();
              }
              doClose(status, trailers);
            });
          } else {
            if (deadline != null && deadline.isExpired()) {
              doClose(Status.DEADLINE_EXCEEDED.withDescription("Deadline exceeded"), new Metadata());
            } else {
              Throwable err = ar2.cause();
              if (err instanceof GrpcErrorException) {
                GrpcErrorException reset = (GrpcErrorException) err;
                doClose(Status.fromCodeValue(reset.status().code), new Metadata());
              } else {
                doClose(Status.fromThrowable(err), new Metadata());
              }
            }
          }
        });
        writeAdapter.init(request, WireFormat.PROTOBUF, new BridgeMessageEncoder<>(methodDescriptor.getRequestMarshaller(), compressor));
      } else {
        Throwable cause = ar1.cause();
        if (cause instanceof StatusException) {
          doClose(((StatusException) cause).getStatus(), new Metadata());
        } else {
          doClose(Status.UNAVAILABLE, new Metadata());
        }
      }
    });
  }

  /**
   * Let the call credentials add their metadata to the request headers before they are sent. The returned
   * future fails with a {@link StatusException} when the credentials fail the call.
   */
  private Future<GrpcClientRequest<RequestT, ResponseT>> applyCredentials(CallCredentials credentials,
                                                                         GrpcClientRequest<RequestT, ResponseT> request,
                                                                         Metadata headers) {
    ContextInternal context = ((GrpcClientRequestImpl<?, ?>) request).context();
    Promise<GrpcClientRequest<RequestT, ResponseT>> promise = context.promise();
    HttpConnection connection = request.connection();
    SecurityLevel securityLevel = connection != null && connection.isSsl() ? SecurityLevel.PRIVACY_AND_INTEGRITY : SecurityLevel.NONE;
    CallCredentials.RequestInfo requestInfo = new CallCredentials.RequestInfo() {
      @Override
      public MethodDescriptor<?, ?> getMethodDescriptor() {
        return methodDescriptor;
      }
      @Override
      public CallOptions getCallOptions() {
        return callOptions;
      }
      @Override
      public SecurityLevel getSecurityLevel() {
        return securityLevel;
      }
      @Override
      public String getAuthority() {
        return authority;
      }
      @Override
      public Attributes getTransportAttrs() {
        return Attributes.EMPTY;
      }
    };
    // Credentials may block, for instance to fetch a token, so they must not run on the event loop
    Executor appExecutor = exec != null ? exec : task -> context.executeBlocking(() -> {
      task.run();
      return null;
    }, false);
    AtomicBoolean done = new AtomicBoolean();
    CallCredentials.MetadataApplier applier = new CallCredentials.MetadataApplier() {
      @Override
      public void apply(Metadata credentialHeaders) {
        if (!done.compareAndSet(false, true)) {
          throw new IllegalStateException("apply() or fail() already called");
        }
        headers.merge(credentialHeaders);
        promise.complete(request);
      }
      @Override
      public void fail(Status status) {
        if (status.isOk()) {
          throw new IllegalArgumentException("Cannot fail with OK status");
        }
        if (!done.compareAndSet(false, true)) {
          throw new IllegalStateException("apply() or fail() already called");
        }
        promise.fail(status.asException());
      }
    };
    try {
      credentials.applyRequestMetadata(requestInfo, appExecutor, applier);
    } catch (Throwable t) {
      if (!done.get()) {
        applier.fail(Status.UNAUTHENTICATED.withDescription("Credentials should use fail() instead of throwing exceptions").withCause(t));
      }
    }
    return promise.future().onFailure(err -> request.cancel());
  }

  private void doClose(Status status, Metadata trailers) {
    Runnable cmd = () -> {
      listener.onClose(status, trailers);
    };
    if (exec == null) {
      cmd.run();
    } else {
      exec.execute(cmd);
    }
  }

  @Override
  public void request(int numMessages) {
    readAdapter.request(numMessages);
  }

  @Override
  public void cancel(String message, Throwable cause) {
    fut.onSuccess(req -> {
      req.cancel();
    });
  }

  @Override
  public void halfClose() {
    fut.onSuccess(req -> {
      req.end();
    });
  }

  @Override
  public void sendMessage(RequestT message) {
    fut.onSuccess(v -> {
      writeAdapter.write(message);
    });
  }
}
