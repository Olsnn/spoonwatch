package com.spoonwatch;

import com.google.gson.Gson;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedDeque;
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
    private static final int WARN_QUEUE_SIZE = 500;

    private final OkHttpClient okHttpClient;
    private final Gson gson;
    private final ConcurrentLinkedDeque<Map<String, Object>> queue = new ConcurrentLinkedDeque<>();

    @Inject
    public EventBatcher(OkHttpClient okHttpClient, Gson gson)
    {
        this.okHttpClient = okHttpClient;
        this.gson = gson;
    }

    public void enqueue(Map<String, Object> event)
    {
        queue.addLast(event);
        int depth = queue.size();
        if (depth >= WARN_QUEUE_SIZE)
        {
            log.warn("[SpoonWatch] Event queue depth is {}; events are being retained for retry", depth);
        }
        else
        {
            log.info("[SpoonWatch] Queued event: {}", gson.toJson(event));
        }
    }

    private void requeue(List<Map<String, Object>> batch)
    {
        // Restore in reverse order at the front so older events remain ahead of newer ones.
        for (int i = batch.size() - 1; i >= 0; i--)
        {
            queue.addFirst(batch.get(i));
        }
        log.warn("[SpoonWatch] Requeued {} events; queue depth is now {}", batch.size(), queue.size());
    }

    public void flush(String serverUrl, String groupCode, String apiToken)
    {
        if (queue.isEmpty() || groupCode == null || groupCode.trim().isEmpty()
            || serverUrl == null || serverUrl.trim().isEmpty()
            || apiToken == null || apiToken.trim().isEmpty())
        {
            return;
        }

        List<Map<String, Object>> batch = new ArrayList<>();
        Map<String, Object> item;
        while ((item = queue.pollFirst()) != null)
        {
            batch.add(item);
        }
        if (batch.isEmpty())
        {
            return;
        }

        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("groupCode", groupCode.trim());
        wrapper.put("events", batch);
        String payload = gson.toJson(wrapper);
        Request request = new Request.Builder()
            .url(serverUrl.trim())
            .header("Authorization", "Bearer " + apiToken.trim())
            .post(RequestBody.create(JSON, payload))
            .build();

        okHttpClient.newCall(request).enqueue(new Callback()
        {
            @Override
            public void onFailure(Call call, IOException e)
            {
                log.warn("[SpoonWatch] Failed to sync {} events; retaining for retry", batch.size(), e);
                requeue(batch);
            }

            @Override
            public void onResponse(Call call, Response response)
            {
                try (response)
                {
                    if (!response.isSuccessful())
                    {
                        log.warn("[SpoonWatch] Server returned HTTP {}; retaining {} events for retry",
                            response.code(), batch.size());
                        requeue(batch);
                    }
                }
            }
        });
    }
}
