package io.vertx.grpc.server.tests.web;

import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpVersion;

public class BinaryServerHttp2Test extends BinaryServerTest {

  @Override
  protected HttpClientOptions httpClientOptions() {
    return new HttpClientOptions().setProtocolVersion(HttpVersion.HTTP_2).setHttp2ClearTextUpgrade(false);
  }
}
