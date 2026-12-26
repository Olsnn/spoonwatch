package com.spoonwatch;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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

@Slf4j
@Singleton
public class EventBatcher
{
    private static final MediaType JSON = MediaType.get("application/json; charset=utf-8");
    private static final int MAX_QUEUE_SIZE = 2_000;
    private static final int MAX_BATCH_SIZE = 100;

    private final OkHttpClient okHttpClient;
    private final Gson gson;
    private final ArrayDeque<Map<String, Object>> queue = new ArrayDeque<>();
    private final AtomicBoolean inFlight = new AtomicBoolean(false);
    private final AtomicLong droppedCount = new AtomicLong();
    private final AtomicLong requeuedCount = new AtomicLong();
    private final AtomicLong sentCount = new AtomicLong();
    private final AtomicBoolean authPaused = new AtomicBoolean(false);
    private final AtomicBoolean badEndpoint = new AtomicBoolean(false);
    private final AtomicLong permanentRejectedCount = new AtomicLong();
    private final AtomicLong queueGeneration = new AtomicLong();

    @Inject
    public EventBatcher(OkHttpClient okHttpClient, Gson gson)
    {
        this.okHttpClient = okHttpClient;
        this.gson = gson;
    }

    public void enqueue(Map<String, Object> event)
    {
        synchronized (queue)
        {
            if (queue.size() >= MAX_QUEUE_SIZE)
            {
                long dropped = droppedCount.incrementAndGet();
                log.error("[SpoonWatch] Event queue is full ({}); dropped newest event {}. Total dropped: {}",
                    MAX_QUEUE_SIZE, event.get("eventId"), dropped);
                return;
            }
            queue.addLast(new LinkedHashMap<>(event));
            log.debug("[SpoonWatch] Queued event {}; queue depth: {}",
                event.get("eventId"), queue.size());
        }
    }

    private void requeue(List<Map<String, Object>> batch, long generation)
    {
        synchronized (queue)
        {
            if (queueGeneration.get() != generation)
            {
                log.info("[SpoonWatch] Discarded {} unsent events after sync was disabled or configuration changed", batch.size());
                return;
            }
            // The failed older batch takes priority. If new arrivals filled the queue,
            // evict newest queued events and account for every eviction explicitly.
            for (int i = batch.size() - 1; i >= 0; i--)
            {
                if (queue.size() >= MAX_QUEUE_SIZE)
                {
                    Map<String, Object> evicted = queue.pollLast();
                    if (evicted != null)
                    {
                        long dropped = droppedCount.incrementAndGet();
                        log.error("[SpoonWatch] Queue overflow while restoring failed batch; evicted newest event {}. Total dropped: {}",
                            evicted.get("eventId"), dropped);
                    }
                }
                queue.addFirst(batch.get(i));
                requeuedCount.incrementAndGet();
            }
            log.warn("[SpoonWatch] Requeued {} failed events; queued={}, requeued total={}, dropped total={}",
                batch.size(), queue.size(), requeuedCount.get(), droppedCount.get());
        }
    }

    public int getQueuedCount()
    {
        synchronized (queue)
        {
            return queue.size();
        }
    }

    public long getDroppedCount()
    {
        return droppedCount.get();
    }

    public long getRequeuedCount()
    {
        return requeuedCount.get();
    }

    public long getSentCount() { return sentCount.get(); }
    public boolean isAuthPaused() { return authPaused.get(); }
    public boolean hasBadEndpoint() { return badEndpoint.get(); }
    public long getPermanentRejectedCount() { return permanentRejectedCount.get(); }
    public void resumeAfterConfigurationChange() { authPaused.set(false); badEndpoint.set(false); }

    public void clearQueue()
    {
        synchronized (queue)
        {
            queueGeneration.incrementAndGet();
            int cleared = queue.size();
            queue.clear();
            if (cleared > 0)
            {
                log.info("[SpoonWatch] Cleared {} queued events because sync was disabled", cleared);
            }
        }
    }

    public void flush(String serverUrl, String groupCode, String apiToken)
    {
        if (groupCode == null || groupCode.trim().isEmpty()
            || serverUrl == null || serverUrl.trim().isEmpty()
            || apiToken == null || apiToken.trim().isEmpty()
            || authPaused.get() || badEndpoint.get() || !inFlight.compareAndSet(false, true))
        {
            return;
        }

        long generation;
        List<Map<String, Object>> batch = new ArrayList<>();
        synchronized (queue)
        {
            generation = queueGeneration.get();
            while (batch.size() < MAX_BATCH_SIZE && !queue.isEmpty())
            {
                batch.add(queue.removeFirst());
            }
        }
        if (batch.isEmpty())
        {
            inFlight.set(false);
            return;
        }

        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("groupCode", groupCode.trim());
        wrapper.put("events", batch);
        String payload = gson.toJson(wrapper);
        try
        {
            Request request = new Request.Builder()
                .url(ServerUrls.events(serverUrl))
                .header("Authorization", "Bearer " + apiToken.trim())
                .post(RequestBody.create(JSON, payload))
                .build();

            okHttpClient.newCall(request).enqueue(new Callback()
        {
            @Override
            public void onFailure(Call call, IOException e)
            {
                try
                {
                    log.warn("[SpoonWatch] Failed to sync {} events; retaining them for retry", batch.size(), e);
                    requeue(batch, generation);
                }
                finally
                {
                    inFlight.set(false);
                }
            }

            @Override
            public void onResponse(Call call, Response response)
            {
                try (response)
                {
                    if (!response.isSuccessful())
                    {
                        int status = response.code();
                        if (status == 401 || status == 403) { authPaused.set(true); log.error("[SpoonWatch] Delivery paused after HTTP {}; check token/group configuration.", status); }
                        else if (status == 404) { badEndpoint.set(true); log.error("[SpoonWatch] Delivery paused: event endpoint returned 404."); }
                        else if (status == 422) { permanentRejectedCount.addAndGet(batch.size()); log.error("[SpoonWatch] Quarantined {} rejected events: {}", batch.size(), batch.stream().map(e -> String.valueOf(e.get("eventId"))).collect(java.util.stream.Collectors.joining(", "))); }
                        else { log.warn("[SpoonWatch] Transient HTTP {}; retaining {} events", status, batch.size()); requeue(batch, generation); }
                        return;
                    }
                    sentCount.addAndGet(batch.size());
                    if (response.body() != null)
                    {
                        try
                        {
                            JsonObject result = gson.fromJson(response.body().string(), JsonObject.class);
                            if (result != null)
                            {
                                log.info("[SpoonWatch] Sync complete: accepted={}, deduplicated={}, queued={}, dropped={}",
                                    result.has("accepted") ? result.get("accepted").getAsInt() : batch.size(),
                                    result.has("deduplicated") ? result.get("deduplicated").getAsInt() : 0,
                                    getQueuedCount(), getDroppedCount());
                            }
                        }
                        catch (Exception parseError)
                        {
                            log.debug("[SpoonWatch] Could not parse sync response summary", parseError);
                        }
                    }
                }
                finally
                {
                    inFlight.set(false);
                }
            }
            });
        }
        catch (RuntimeException e)
        {
            log.error("[SpoonWatch] Could not create or queue event batch; retaining {} events", batch.size(), e);
            requeue(batch, generation);
            inFlight.set(false);
        }
    }
}
