package com.spoonwatch;
import com.google.gson.Gson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.inject.Inject;
import javax.inject.Singleton;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
@Slf4j @Singleton public class EventBatcher {
  private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
  private static final int MAX_QUEUE_SIZE = 500;
  private final OkHttpClient okHttpClient;
  private final Gson gson;
  @SuppressWarnings("rawtypes") private final ConcurrentLinkedQueue queue = new ConcurrentLinkedQueue();
  @Inject public EventBatcher(OkHttpClient okHttpClient, Gson gson) { this.okHttpClient = okHttpClient; this.gson = gson; }
  @SuppressWarnings("unchecked") public void enqueue(Map event) {
    if (queue.size() >= MAX_QUEUE_SIZE) { queue.poll(); }
    queue.add(event);
    log.info("[SpoonWatch] Queued event: {}", gson.toJson(event));
  }
  @SuppressWarnings("unchecked") private void requeue(List batch) {
    for (Object item : batch) {
      if (queue.size() >= MAX_QUEUE_SIZE) { break; }
      queue.add(item);
    }
  }
  @SuppressWarnings("unchecked") public void flush(String serverUrl, String groupCode) {
    if (queue.isEmpty() || groupCode == null || groupCode.trim().isEmpty()) return;
    if (serverUrl == null || serverUrl.trim().isEmpty()) return;
    List batch = new ArrayList();
    Object item; while ((item = queue.poll()) != null) batch.add(item);
    Map wrapper = new LinkedHashMap(); wrapper.put("groupCode", groupCode.trim()); wrapper.put("events", batch);
    String payload = gson.toJson(wrapper);
    Request request = new Request.Builder().url(serverUrl.trim()).post(RequestBody.create(JSON, payload)).build();
    okHttpClient.newCall(request).enqueue(new Callback() {
      public void onFailure(Call call, IOException e) {
        log.debug("[SpoonWatch] Failed to sync {} events ({}), re-queueing", batch.size(), e.getMessage());
        requeue(batch);
      }
      public void onResponse(Call call, Response response) {
        try (response) {
          if (!response.isSuccessful()) {
            log.debug("[SpoonWatch] Server returned HTTP {}, re-queueing {} events", response.code(), batch.size());
            requeue(batch);
          }
        }
      }
    });
  }
}
