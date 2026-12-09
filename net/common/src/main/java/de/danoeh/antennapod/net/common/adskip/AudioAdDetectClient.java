package de.danoeh.antennapod.net.common.adskip;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import de.danoeh.antennapod.storage.preferences.AdSkipPreferences;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSink;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.concurrent.TimeUnit;

public final class AudioAdDetectClient {
    public interface UploadProgressListener {
        void onProgress(long bytesSent, long totalBytes);
    }

    public static final class ApiException extends IOException {
        public final int code;
        public final long retryAfterSeconds;

        ApiException(int code, long retryAfterSeconds) {
            super("Analysis HTTP " + code);
            this.code = code;
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    private static final OkHttpClient SHARED_CLIENT = new OkHttpClient();
    private final OkHttpClient uploadClient;
    private final OkHttpClient controlClient;
    private final HttpUrl origin;
    private final String token;
    private volatile Call activeCall;

    public AudioAdDetectClient(String origin, String token) {
        this(origin, token, SHARED_CLIENT);
    }

    AudioAdDetectClient(String origin, String token, OkHttpClient baseClient) {
        uploadClient = baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .protocols(Collections.singletonList(Protocol.HTTP_1_1))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(590, TimeUnit.SECONDS)
                .writeTimeout(590, TimeUnit.SECONDS)
                .callTimeout(590, TimeUnit.SECONDS)
                .build();
        controlClient = baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .writeTimeout(25, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .build();
        this.origin = HttpUrl.get(AdSkipPreferences.validateOrigin(origin));
        this.token = token;
    }

    public JSONObject upload(File file, String sha256, String key) throws IOException, JSONException {
        return upload(file, sha256, key, null, null);
    }

    public JSONObject upload(File file, String sha256, String key, @Nullable Runnable onTransferStarted)
            throws IOException, JSONException {
        return upload(file, sha256, key, onTransferStarted, null);
    }

    public JSONObject upload(File file, String sha256, String key, @Nullable Runnable onTransferStarted,
            @Nullable UploadProgressListener progressListener) throws IOException, JSONException {
        HttpUrl url = route(null, null).newBuilder().addPathSegment("upload")
                .addQueryParameter("expected_sha256", sha256).build();
        MediaType contentType = MediaType.get("application/octet-stream");
        long totalBytes = file.length();
        RequestBody body = new RequestBody() {
            private boolean notified;

            @Nullable
            @Override
            public MediaType contentType() {
                return contentType;
            }

            @Override
            public long contentLength() {
                return totalBytes;
            }

            @Override
            public boolean isOneShot() {
                return true;
            }

            @Override
            public void writeTo(@NonNull BufferedSink sink) throws IOException {
                if (!notified && onTransferStarted != null) {
                    notified = true;
                    onTransferStarted.run();
                }
                long sent = 0;
                if (progressListener != null) {
                    progressListener.onProgress(0, totalBytes);
                }
                try (FileInputStream stream = new FileInputStream(file)) {
                    byte[] buffer = new byte[65536];
                    int count;
                    long sinceFlush = 0;
                    while ((count = stream.read(buffer)) != -1) {
                        sink.write(buffer, 0, count);
                        sent += count;
                        sinceFlush += count;
                        if (sinceFlush >= 262144) {
                            sink.flush();
                            sinceFlush = 0;
                        }
                        if (progressListener != null) {
                            progressListener.onProgress(sent, totalBytes);
                        }
                    }
                    sink.flush();
                }
            }
        };
        return execute(uploadClient, new Request.Builder().url(url)
                .header("Idempotency-Key", key)
                .header("Connection", "close")
                .post(body), 202);
    }

    public JSONObject status(String jobId) throws IOException, JSONException {
        return execute(controlClient, new Request.Builder().url(route(jobId, null)).get(), 200);
    }

    public JSONObject result(String jobId) throws IOException, JSONException {
        return execute(controlClient, new Request.Builder().url(route(jobId, "result")).get(), 200);
    }

    public JSONObject action(String jobId, String action) throws IOException, JSONException {
        if (!"retry".equals(action) && !"cancel".equals(action)) {
            throw new IllegalArgumentException("Invalid action");
        }
        return execute(controlClient, new Request.Builder().url(route(jobId, action))
                .post(RequestBody.create(new byte[0], null)), 202);
    }

    private HttpUrl route(String jobId, String operation) {
        HttpUrl.Builder builder = origin.newBuilder().addPathSegment("v1").addPathSegment("analyses");
        if (jobId != null) {
            builder.addPathSegment(jobId);
        }
        if (operation != null) {
            builder.addPathSegment(operation);
        }
        return builder.build();
    }

    private JSONObject execute(OkHttpClient httpClient, Request.Builder request, int expectedCode)
            throws IOException, JSONException {
        Call call = httpClient.newCall(request.header("Authorization", "Bearer " + token).build());
        activeCall = call;
        try (Response response = call.execute()) {
            if (response.code() != expectedCode) {
                long retryAfter = 0;
                try {
                    retryAfter = Long.parseLong(response.header("Retry-After", "0"));
                } catch (NumberFormatException ignored) {
                    retryAfter = 0;
                }
                throw new ApiException(response.code(), Math.max(0, retryAfter));
            }
            if (response.body() == null) {
                throw new IOException("Missing response");
            }
            try (var stream = response.body().byteStream()) {
                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buffer = new byte[8192];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (body.size() + count > 4 * 1024 * 1024) {
                        throw new IOException("Response too large");
                    }
                    body.write(buffer, 0, count);
                }
                return new JSONObject(body.toString(StandardCharsets.UTF_8.name()));
            }
        } finally {
            activeCall = null;
        }
    }

    public void cancel() {
        Call call = activeCall;
        if (call != null) {
            call.cancel();
        }
    }
}
