package io.flowcatalyst.platform.shared.payloadstore;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.core.checksums.RequestChecksumCalculation;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/// An in-process fake of the two S3 calls the payload store makes, PutObject and a ranged
/// GetObject, for the real AWS SDK client, path-style. It records each request and can be
/// told to answer the next GETs with an error, or with more bytes than the range asked.
final class PayloadFakeS3 implements AutoCloseable {

    record Request(String method, String path, String range, String contentType, int bodyLength) {
    }

    /// An error answer: status and, when not null, the S3 error code in an XML body.
    record Failure(int status, String code) {
    }

    private final HttpServer server;
    final Map<String, byte[]> objects = new ConcurrentHashMap<>();
    final List<Request> requests = new CopyOnWriteArrayList<>();
    volatile Failure getFailure;
    volatile Failure putFailure;
    /// Answer every GET with the whole object, ignoring the range.
    volatile boolean ignoreRange;

    private PayloadFakeS3(HttpServer server) {
        this.server = server;
    }

    static PayloadFakeS3 start() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var fake = new PayloadFakeS3(server);
        server.createContext("/", fake::handle);
        server.start();
        return fake;
    }

    S3Client client() {
        return S3Client.builder()
                .endpointOverride(URI.create("http://127.0.0.1:" + server.getAddress().getPort()))
                .forcePathStyle(true)
                .region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create())
                .requestChecksumCalculation(RequestChecksumCalculation.WHEN_REQUIRED)
                .build();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    private void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String path = ex.getRequestURI().getPath();
            switch (ex.getRequestMethod()) {
                case "PUT" -> {
                    byte[] body = ex.getRequestBody().readAllBytes();
                    requests.add(new Request("PUT", path, null, ex.getRequestHeaders().getFirst("Content-Type"), body.length));
                    if (putFailure != null) {
                        fail(ex, putFailure);
                        return;
                    }
                    objects.put(path, body);
                    ex.getResponseHeaders().add("ETag", "\"fake\"");
                    ex.sendResponseHeaders(200, -1);
                }
                case "GET" -> {
                    String range = ex.getRequestHeaders().getFirst("Range");
                    requests.add(new Request("GET", path, range, null, 0));
                    if (getFailure != null) {
                        fail(ex, getFailure);
                        return;
                    }
                    byte[] obj = objects.get(path);
                    if (obj == null) {
                        fail(ex, new Failure(404, "NoSuchKey"));
                        return;
                    }
                    byte[] body = ignoreRange || range == null ? obj : slice(obj, range);
                    ex.sendResponseHeaders(range == null || ignoreRange ? 200 : 206, body.length);
                    try (OutputStream out = ex.getResponseBody()) {
                        out.write(body);
                    }
                }
                default -> ex.sendResponseHeaders(405, -1);
            }
        }
    }

    private static byte[] slice(byte[] obj, String range) {
        String[] bounds = range.substring("bytes=".length()).split("-");
        int from = Integer.parseInt(bounds[0]);
        int to = Math.min(Integer.parseInt(bounds[1]), obj.length - 1);
        return from > to ? new byte[0] : Arrays.copyOfRange(obj, from, to + 1);
    }

    private static void fail(HttpExchange ex, Failure f) throws IOException {
        if (f.code() == null) {
            ex.sendResponseHeaders(f.status(), -1);
            return;
        }
        byte[] xml = ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Error><Code>" + f.code()
                + "</Code><Message>fake</Message><RequestId>fake</RequestId></Error>").getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/xml");
        ex.sendResponseHeaders(f.status(), xml.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(xml);
        }
    }
}
