package com.spoonwatch;

import com.google.inject.Provides;
import com.google.gson.Gson;
import java.awt.image.BufferedImage;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import javax.inject.Inject;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.ChatMessageType;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.api.events.ChatMessage;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.util.Text;
import okhttp3.OkHttpClient;


@Slf4j
@PluginDescriptor(
	name = "SpoonWatch",
	description = "Group Ironman loot, death, and dry-streak tracker for your squad.",
	tags = {"gim", "group", "ironman", "loot", "tracker", "spoon"}
)
public class SpoonWatchPlugin extends Plugin
{
	@Inject
	private Gson gson;

	@Inject
	private Client client;

	@Inject
	private SpoonWatchConfig config;

	@Inject
	private ItemManager itemManager;

	@Inject
	private EventBatcher batcher;

	@Inject
	private ClientToolbar clientToolbar;

	@Inject
	private OkHttpClient okHttpClient;

	private ScheduledExecutorService scheduler;
	private ScheduledFuture<?> pollTask;
	private SpoonWatchPanel panel;
	private NavigationButton navButton;
	private volatile boolean stopping;
	private String lastServerUrl;
	private String lastGroupCode;
	private String lastApiToken;

	@Provides
	SpoonWatchConfig provideConfig(ConfigManager configManager)
	{
		return configManager.getConfig(SpoonWatchConfig.class);
	}

	@Override
	protected void startUp()
	{
		log.info("SpoonWatch started!");
		stopping = false;
		final SpoonWatchPanel activePanel = new SpoonWatchPanel(okHttpClient, itemManager, gson);
		panel = activePanel;
		activePanel.syncConfig(config.serverUrl(), config.groupCode(), config.apiToken());

		scheduler = Executors.newSingleThreadScheduledExecutor();
		final ScheduledExecutorService activeScheduler = scheduler;
		activePanel.setBackgroundRunner(task -> {
			if (stopping) { return; }
			try { activeScheduler.execute(() -> { if (!stopping) { task.run(); } }); }
			catch (RejectedExecutionException ignored) { }
		});
		activePanel.setOnManualRefresh(() -> {
			try
			{
				activeScheduler.execute(() -> {
					if (stopping) { return; }
					syncPanelConfiguration(activePanel);
					if (!config.syncEnabled())
					{
						batcher.clearQueue();
					}
					else if (activePanel.hasValidServerConfig())
					{
						activePanel.pollEvents(config.groupCode(), config.apiToken());
					}
				});
			}
			catch (RejectedExecutionException ignored) { }
		});

		navButton = NavigationButton.builder()
			.tooltip("SpoonWatch")
			.icon(loadIcon())
			.priority(5)
			.panel(activePanel)
			.build();
		clientToolbar.addNavigation(navButton);

		pollTask = activeScheduler.scheduleAtFixedRate(() -> {
			if (stopping) { return; }
			syncPanelConfiguration(activePanel);
			if (config.syncEnabled() && activePanel.hasValidServerConfig())
			{
				try
				{
					batcher.flush(config.serverUrl(), config.groupCode(), config.apiToken());
					activePanel.pollEvents(config.groupCode(), config.apiToken());
				}
				catch (RuntimeException ex)
				{
					log.warn("SpoonWatch polling skipped due to invalid configuration", ex);
					activePanel.setStatus("Check SpoonWatch configuration");
				}
			}
			else if (!config.syncEnabled()) { batcher.clearQueue(); }
		}, 2, 15, TimeUnit.SECONDS);
	}

	private synchronized void syncPanelConfiguration(SpoonWatchPanel activePanel)
	{
		String serverUrl = config.serverUrl();
		String groupCode = config.groupCode();
		String apiToken = config.apiToken();
		if (!java.util.Objects.equals(lastServerUrl, serverUrl)
			|| !java.util.Objects.equals(lastGroupCode, groupCode)
			|| !java.util.Objects.equals(lastApiToken, apiToken))
		{
			batcher.resumeAfterConfigurationChange();
			lastServerUrl = serverUrl;
			lastGroupCode = groupCode;
			lastApiToken = apiToken;
		}
		activePanel.syncConfig(serverUrl, groupCode, apiToken);
	}

	@Override
	protected void shutDown()
	{
		stopping = true;
		if (navButton != null)
		{
			clientToolbar.removeNavigation(navButton);
			navButton = null;
		}
		if (pollTask != null) { pollTask.cancel(true); pollTask = null; }
		if (scheduler != null)
		{
			scheduler.shutdownNow();
			scheduler = null;
		}
		SpoonWatchPanel stoppedPanel = panel;
		panel = null;
		if (stoppedPanel != null)
		{
			stoppedPanel.setBackgroundRunner(null);
			stoppedPanel.setOnManualRefresh(null);
		}
		log.info("SpoonWatch stopped with {} queued events; shutdown delivery is not guaranteed.", batcher.getQueuedCount());
		log.info("SpoonWatch stopped!");
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged event)
	{
		if (!"spoonwatch".equals(event.getGroup()))
		{
			return;
		}
		if ("syncEnabled".equals(event.getKey()) && !config.syncEnabled())
		{
			batcher.clearQueue();
		}
		if ("serverUrl".equals(event.getKey()) || "groupCode".equals(event.getKey()) || "apiToken".equals(event.getKey()))
		{
			batcher.resumeAfterConfigurationChange();
			SpoonWatchPanel activePanel = panel;
			if (activePanel != null && !stopping)
			{
				syncPanelConfiguration(activePanel);
			}
		}
	}

	@Subscribe
	public void onLootReceived(LootReceived event)
	{
		handleLoot("LOOT", event.getName(), event.getItems());
	}

	@Subscribe
	public void onChatMessage(ChatMessage event)
	{
		if (!config.syncEnabled() || event.getType() != ChatMessageType.GAMEMESSAGE)
		{
			return;
		}

		String msg = Text.removeTags(event.getMessage());
		if (msg.contains("New item added to your collection log:"))
		{
			enqueueSimpleEvent("CLOG", msg);
		}
		else if (msg.contains("Oh dear, you are dead!"))
		{
			enqueueSimpleEvent("DEATH", "Died");
		}
		else if (msg.contains("You have a funny feeling like you're being followed")
			|| msg.contains("You feel something weird sneaking into your backpack"))
		{
			enqueueSimpleEvent("PET", msg);
		}
	}

	private void handleLoot(String type, String source, Collection<ItemStack> items)
	{
		if (!config.syncEnabled() || items == null || items.isEmpty())
		{
			return;
		}

		List<Map<String, Object>> itemList = new ArrayList<>();
		long totalValue = 0;

		for (ItemStack item : items)
		{
			long price = itemManager.getItemPrice(item.getId());
			long stackValue;
			try { stackValue = Math.multiplyExact(price, (long) item.getQuantity()); totalValue = Math.addExact(totalValue, stackValue); }
			catch (ArithmeticException overflow) { log.warn("Skipping loot event due to GP arithmetic overflow"); return; }
			if (stackValue < 0 || stackValue > 2_000_000_000_000L || totalValue > 2_000_000_000_000L) { log.warn("Skipping loot event outside accepted GP bounds"); return; }

			Map<String, Object> entry = new HashMap<>();
			entry.put("id", item.getId());
			entry.put("name", itemManager.getItemComposition(item.getId()).getName());
			entry.put("qty", item.getQuantity());
			entry.put("value", stackValue);
			itemList.add(entry);
		}

		if (totalValue < config.minValue())
		{
			return;
		}

		Map<String, Object> payload = baseEvent(type, source);
		payload.put("items", itemList);
		payload.put("totalValue", totalValue);
		batcher.enqueue(payload);
	}

	private void enqueueSimpleEvent(String type, String source)
	{
		batcher.enqueue(baseEvent(type, source));
	}

	private Map<String, Object> baseEvent(String type, String source)
	{
		Player local = client.getLocalPlayer();
		String rsn = (local != null && local.getName() != null) ? local.getName() : "Unknown";

		Map<String, Object> map = new HashMap<>();
		map.put("rsn", rsn);
		map.put("type", type);
		map.put("source", source != null ? source : "Unknown");
		map.put("createdAt", Instant.now().toString());
		map.put("eventId", UUID.randomUUID().toString());
		return map;
	}

	private BufferedImage loadIcon()
	{
		try (var in = SpoonWatchPlugin.class.getResourceAsStream("icon.png"))
		{
			if (in != null)
			{
				return ImageIO.read(in);
			}
		}
		catch (Exception ignored)
		{
		}
		return new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
	}
}