package com.spoonwatch;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridLayout;
import java.awt.Insets;
import java.awt.RenderingHints;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import javax.swing.BorderFactory;
import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.ImageIcon;
import javax.swing.JButton;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.PluginPanel;
import net.runelite.client.util.AsyncBufferedImage;
import net.runelite.client.util.LinkBrowser;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

@Slf4j
public class SpoonWatchPanel extends PluginPanel
{
	private final Gson gson;
	private static final NumberFormat GP_FORMAT = NumberFormat.getIntegerInstance(Locale.US);
	private static final int GRID_COLS = 5;
	private static final long HIGH_VALUE_GP = 500_000L;
	private static final Color ACCENT_HYPE = new Color(0xD9, 0x77, 0x06);
	private static final Color ACCENT_CLOG = new Color(0x10, 0xB9, 0x81);
	private static final Color ACCENT_PET = new Color(0xA8, 0x55, 0xF7);
	private static final Color ACCENT_DEATH = new Color(0xEF, 0x44, 0x44);
	private static final Color[] MEMBER_PALETTE = new Color[]
	{
		new Color(0x38, 0xBD, 0xF8), // sky
		new Color(0x34, 0xD3, 0x99), // mint
		new Color(0xFB, 0xBF, 0x24), // amber
		new Color(0xF4, 0x72, 0xB6), // pink
		new Color(0xA7, 0x8B, 0xFA), // violet
		new Color(0xFB, 0x92, 0x3C)  // coral
	};

	private final OkHttpClient httpClient;
	private final ItemManager itemManager;
	private final JTextField groupInput = new JTextField();
	private final JLabel statusLabel = new JLabel("Idle", SwingConstants.CENTER);
	private final JPanel filterPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
	private final JPanel listPanel = new JPanel();
	private final JButton feedTabBtn = new JButton("Feed");
	private final JButton boardTabBtn = new JButton("Leaderboard");
	private final JButton weekBtn = new JButton("7d");
	private final JButton monthBtn = new JButton("30d");
	private final JButton allTimeBtn = new JButton("All-time");
	private final JPanel boardRangePanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));

	private volatile String boardRange = "7d";
	private volatile String serverUrl = "http://127.0.0.1:8000";
	private volatile String apiToken = "";
	private volatile String groupInputSnapshot = "";
	private volatile boolean serverConfigValid = true;
	private volatile boolean disposed;
	private Runnable onManualRefresh;
	private Consumer<Runnable> backgroundRunner;
	private volatile boolean showingBoard = false;
	private volatile String selectedRsn = "ALL";
	private volatile JsonArray lastEvents = new JsonArray();
	private volatile String lastCode = "";

	public SpoonWatchPanel(OkHttpClient httpClient, ItemManager itemManager, Gson gson)
	{
		super(false);
		this.httpClient = httpClient;
		this.itemManager = itemManager;
		this.gson = gson;
		groupInput.getDocument().addDocumentListener(new DocumentListener()
		{
			private void updateSnapshot() { groupInputSnapshot = groupInput.getText().trim(); }
			@Override public void insertUpdate(DocumentEvent e) { updateSnapshot(); }
			@Override public void removeUpdate(DocumentEvent e) { updateSnapshot(); }
			@Override public void changedUpdate(DocumentEvent e) { updateSnapshot(); }
		});
		setLayout(new BorderLayout(0, 8));
		setBackground(ColorScheme.DARK_GRAY_COLOR);
		setBorder(new EmptyBorder(8, 6, 8, 6));
		add(buildHeader(), BorderLayout.NORTH);

		listPanel.setLayout(new BoxLayout(listPanel, BoxLayout.Y_AXIS));
		listPanel.setBackground(ColorScheme.DARK_GRAY_COLOR);
		JScrollPane scrollPane = new JScrollPane(listPanel);
		scrollPane.setBorder(null);
		scrollPane.setHorizontalScrollBarPolicy(JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
		scrollPane.getVerticalScrollBar().setUnitIncrement(16);
		add(scrollPane, BorderLayout.CENTER);
	}

	public void setBackgroundRunner(Consumer<Runnable> backgroundRunner)
	{
		this.backgroundRunner = backgroundRunner;
	}
	public void dispose()
	{
		disposed = true;
		backgroundRunner = task -> { };
		onManualRefresh = null;
	}

	private void runBackground(Runnable task)
	{
		if (disposed || task == null)
		{
			return;
		}
		Consumer<Runnable> runner = this.backgroundRunner;
		if (runner != null)
		{
			try
			{
				runner.accept(task);
				return;
			}
			catch (RejectedExecutionException ignored)
			{
				// Executor is shutting down; fall back to EDT if needed.
			}
		}
		if (!disposed) { SwingUtilities.invokeLater(() -> { if (!disposed) { task.run(); } }); }
	}

	private static Font boldFont(int size)
	{
		return new Font(Font.SANS_SERIF, Font.BOLD, size);
	}

	private static Font regularFont(int size)
	{
		return new Font(Font.SANS_SERIF, Font.PLAIN, size);
	}

	private static Color colorForRsn(String rsn)
	{
		if (rsn == null || rsn.isEmpty())
		{
			return ColorScheme.LIGHT_GRAY_COLOR;
		}
		int idx = Math.floorMod(rsn.toLowerCase(Locale.ROOT).hashCode(), MEMBER_PALETTE.length);
		return MEMBER_PALETTE[idx];
	}

	private JPanel buildHeader()
	{
		JPanel header = new JPanel();
		header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
		header.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		header.setBorder(new EmptyBorder(8, 8, 8, 8));

		JLabel title = new JLabel("SpoonWatch", SwingConstants.CENTER);
		title.setFont(boldFont(14));
		title.setForeground(Color.WHITE);
		title.setAlignmentX(Component.CENTER_ALIGNMENT);
		title.setMaximumSize(new Dimension(Integer.MAX_VALUE, title.getPreferredSize().height));
		header.add(title);

		JPanel groupRow = new JPanel(new BorderLayout(6, 0));
		groupRow.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		groupRow.setBorder(new EmptyBorder(6, 0, 6, 0));
		JLabel groupLabel = new JLabel("Group:");
		groupLabel.setFont(regularFont(12));
		groupLabel.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
		groupRow.add(groupLabel, BorderLayout.WEST);
		groupInput.setFont(regularFont(12));
		groupInput.setBackground(ColorScheme.DARK_GRAY_COLOR);
		groupInput.setForeground(Color.WHITE);
		groupInput.setCaretColor(Color.WHITE);
		groupRow.add(groupInput, BorderLayout.CENTER);
		header.add(groupRow);

		JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 0));
		buttons.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		JButton refreshBtn = new JButton("Refresh");
		refreshBtn.setFont(boldFont(11));
		refreshBtn.addActionListener(e -> {
			if (onManualRefresh != null)
			{
				onManualRefresh.run();
			}
		});
		buttons.add(refreshBtn);
		JButton openFeedBtn = new JButton("Open Feed");
		openFeedBtn.setFont(boldFont(11));
		openFeedBtn.addActionListener(e -> openFeedInBrowser());
		buttons.add(openFeedBtn);
		header.add(buttons);

		JPanel tabs = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 4));
		tabs.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		feedTabBtn.setFont(boldFont(11));
		boardTabBtn.setFont(boldFont(11));
		feedTabBtn.addActionListener(e -> switchTab(false));
		boardTabBtn.addActionListener(e -> switchTab(true));
		styleTabs();
		tabs.add(feedTabBtn);
		tabs.add(boardTabBtn);
		header.add(tabs);

		boardRangePanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		for (JButton rangeButton : new JButton[]{weekBtn, monthBtn, allTimeBtn})
		{
			rangeButton.setFont(boldFont(10));
			rangeButton.setMargin(new Insets(2, 6, 2, 6));
			boardRangePanel.add(rangeButton);
		}
		weekBtn.addActionListener(e -> setBoardRange("7d"));
		monthBtn.addActionListener(e -> setBoardRange("30d"));
		allTimeBtn.addActionListener(e -> setBoardRange("all"));
		header.add(boardRangePanel);
		styleBoardRanges();

		filterPanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		header.add(filterPanel);

		statusLabel.setFont(regularFont(11));
		statusLabel.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
		statusLabel.setAlignmentX(Component.CENTER_ALIGNMENT);
		statusLabel.setMaximumSize(new Dimension(Integer.MAX_VALUE, statusLabel.getPreferredSize().height));
		statusLabel.setBorder(new EmptyBorder(4, 0, 0, 0));
		header.add(statusLabel);

		return header;
	}

	private void rebuildFilterButtons(JsonArray events)
	{
		Set<String> members = new LinkedHashSet<>();
		for (JsonElement el : events)
		{
			if (el.isJsonObject())
			{
				members.add(optString(el.getAsJsonObject(), "rsn", "Unknown"));
			}
		}
		if (!"ALL".equals(selectedRsn) && !members.contains(selectedRsn))
		{
			selectedRsn = "ALL";
		}
		filterPanel.removeAll();
		filterPanel.add(makeFilterButton("ALL", "All"));
		for (String rsn : members)
		{
			filterPanel.add(makeFilterButton(rsn, rsn));
		}
		filterPanel.revalidate();
		filterPanel.repaint();
	}

	private JButton makeFilterButton(String rsnKey, String label)
	{
		JButton btn = new JButton(label);
		btn.setFont(boldFont(10));
		boolean active = rsnKey.equals(selectedRsn);
		Color memberColor = "ALL".equals(rsnKey) ? Color.YELLOW : colorForRsn(rsnKey);
		btn.setForeground(active ? Color.BLACK : memberColor);
		btn.setBackground(active ? memberColor : ColorScheme.DARK_GRAY_COLOR);
		btn.setOpaque(true);
		btn.setMargin(new Insets(2, 6, 2, 6));
		btn.addActionListener(e -> {
			selectedRsn = rsnKey;
			rebuildFilterButtons(lastEvents);
			if (!lastCode.isEmpty())
			{
				final JsonArray eventsSnapshot = lastEvents;
				final String codeSnapshot = lastCode;
				runBackground(() -> renderActiveView(eventsSnapshot, codeSnapshot, eventsSnapshot.size()));
			}
		});
		return btn;
	}

	private JsonArray filterEventsByRsn(JsonArray events)
	{
		if ("ALL".equals(selectedRsn))
		{
			return events;
		}
		JsonArray filtered = new JsonArray();
		for (JsonElement el : events)
		{
			if (!el.isJsonObject())
			{
				continue;
			}
			JsonObject ev = el.getAsJsonObject();
			if (selectedRsn.equals(optString(ev, "rsn", "Unknown")))
			{
				filtered.add(ev);
			}
		}
		return filtered;
	}

	private void switchTab(boolean board)
	{
		showingBoard = board;
		styleTabs();
		boardRangePanel.setVisible(board);
		filterPanel.setVisible(!board);
		if (!lastCode.isEmpty())
		{
			final JsonArray eventsSnapshot = lastEvents;
			final String codeSnapshot = lastCode;
			runBackground(() -> renderActiveView(eventsSnapshot, codeSnapshot, eventsSnapshot.size()));
		}
	}

	private void setBoardRange(String range)
	{
		boardRange = range;
		styleBoardRanges();
		if (showingBoard && !lastCode.isEmpty())
		{
			final JsonArray eventsSnapshot = lastEvents;
			final String codeSnapshot = lastCode;
			runBackground(() -> renderActiveView(eventsSnapshot, codeSnapshot, eventsSnapshot.size()));
		}
	}

	private void styleBoardRanges()
	{
		weekBtn.setForeground("7d".equals(boardRange) ? Color.YELLOW : ColorScheme.LIGHT_GRAY_COLOR);
		monthBtn.setForeground("30d".equals(boardRange) ? Color.YELLOW : ColorScheme.LIGHT_GRAY_COLOR);
		allTimeBtn.setForeground("all".equals(boardRange) ? Color.YELLOW : ColorScheme.LIGHT_GRAY_COLOR);
	}

	private void styleTabs()
	{
		feedTabBtn.setForeground(!showingBoard ? Color.YELLOW : ColorScheme.LIGHT_GRAY_COLOR);
		boardTabBtn.setForeground(showingBoard ? Color.YELLOW : ColorScheme.LIGHT_GRAY_COLOR);
	}

	public void setOnManualRefresh(Runnable callback)
	{
		this.onManualRefresh = callback;
	}

	public void syncConfig(String serverUrl, String groupCode, String apiToken)
	{
		try
		{
			this.serverUrl = ServerUrls.normalizeBase(serverUrl);
		}
		catch (IllegalArgumentException ex)
		{
			serverConfigValid = false;
			setStatus("Invalid server URL: " + ex.getMessage());
			return;
		}
		serverConfigValid = true;
		this.apiToken = apiToken == null ? "" : apiToken.trim();
		SwingUtilities.invokeLater(() -> {
			if (disposed) { return; }
			if (groupInputSnapshot.isBlank() && groupCode != null)
			{
				groupInput.setText(groupCode);
			}
		});
	}

	public boolean hasValidServerConfig() { return serverConfigValid; }

	public void pollEvents(String fallbackGroupCode, String apiToken)
	{
		if (!serverConfigValid) { return; }
		String code = groupInputSnapshot;
		if (code.isEmpty() && fallbackGroupCode != null)
		{
			code = fallbackGroupCode.trim();
		}
		if (code.isEmpty())
		{
			setStatus("Set a group code");
			return;
		}
		String encoded = URLEncoder.encode(code, StandardCharsets.UTF_8);
		String token = apiToken == null ? "" : apiToken.trim();
		this.apiToken = token;
		if (token.isEmpty())
		{
			setStatus("Set an API token");
			return;
		}
		String url = ServerUrls.events(serverUrl) + "?groupCode=" + encoded + "&limit=100";
		Request req = new Request.Builder().url(url).header("Authorization", "Bearer " + token).build();
		try (Response res = httpClient.newCall(req).execute())
		{
			if (!res.isSuccessful() || res.body() == null)
			{
				setStatus(res.code() == 401 ? "Unauthorized: check API token" : res.code() == 403 ? "Forbidden: token/group mismatch" : "HTTP " + res.code());
				return;
			}
			String body = res.body().string();
			JsonObject root = gson.fromJson(body, JsonObject.class);
			JsonArray events = root != null && root.has("events") && root.get("events").isJsonArray()
				? root.getAsJsonArray("events")
				: new JsonArray();
			lastEvents = events;
			lastCode = code;
			SwingUtilities.invokeLater(() -> { if (!disposed) { rebuildFilterButtons(events); } });
			renderActiveView(events, code, events.size());
		}
		catch (Exception ex)
		{
			log.debug("SpoonWatch panel poll failed", ex);
			setStatus("Offline / error");
		}
	}

	private void renderActiveView(JsonArray events, String code, int rawCount)
	{
		JsonArray visible = filterEventsByRsn(events);
		if (showingBoard)
		{
			renderBoard(visible, code, rawCount);
		}
		else
		{
			List<LootGroup> grouped = groupEvents(visible);
			renderGroups(grouped, code, visible.size(), rawCount);
		}
	}

	private void renderBoard(JsonArray events, String code, int rawCount)
	{
		if (disposed) { return; }
		if (!serverConfigValid) { setStatus("Invalid server URL"); return; }
		String encodedCode = URLEncoder.encode(code, StandardCharsets.UTF_8);
		String url = ServerUrls.leaderboard(serverUrl) + "?groupCode=" + encodedCode + "&range=" + boardRange;
		Request req = new Request.Builder().url(url).header("Authorization", "Bearer " + apiToken).build();
		try (Response res = httpClient.newCall(req).execute())
		{
			if (!res.isSuccessful() || res.body() == null)
			{
				setStatus(res.code() == 401 ? "Unauthorized: check API token" : res.code() == 403 ? "Forbidden: token/group mismatch" : "Leaderboard HTTP " + res.code());
				return;
			}
			JsonObject root = gson.fromJson(res.body().string(), JsonObject.class);
			JsonObject categories = root != null && root.has("categories") && root.get("categories").isJsonObject()
				? root.getAsJsonObject("categories") : new JsonObject();
			SwingUtilities.invokeLater(() -> {
				if (disposed) { return; }
				listPanel.removeAll();
				JsonObject spoon = root != null && root.has("latestSpoon") && root.get("latestSpoon").isJsonObject()
					? root.getAsJsonObject("latestSpoon") : null;
				if (spoon != null)
				{
					String headline = optString(spoon, "player", "Unknown") + " - " + optString(spoon, "source", "Unknown");
					String detail = optString(spoon, "itemsSummary", "") + " (" + formatCompactGp(optLong(spoon, "value", 0)) + " gp)";
					listPanel.add(buildHighlightCard("LATEST SPOON", headline, detail, ACCENT_HYPE));
					listPanel.add(Box.createVerticalStrut(8));
				}
				String[][] sections = {
					{"BIGGEST BANKROLLER", "bankroller", "estimatedGp"},
					{"THE SPOON AWARD", "spoon", "bestDropValue"},
					{"MOST ACTIVE", "mostActive", "eventCount"},
					{"MOST DEATHS / WALL OF SHAME", "mostDeaths", "deathCount"}
				};
				for (String[] section : sections)
				{
					listPanel.add(buildHighlightCard(section[0], "", "", ACCENT_HYPE));
					JsonArray ranks = categories.has(section[1]) && categories.get(section[1]).isJsonArray()
						? categories.getAsJsonArray(section[1]) : new JsonArray();
					int rank = 1;
					for (JsonElement element : ranks)
					{
						if (!element.isJsonObject())
						{
							continue;
						}
						JsonObject player = element.getAsJsonObject();
						String name = optString(player, "player", "Unknown");
						long score = optLong(player, section[2], 0);
						String suffix = "estimatedGp".equals(section[2]) || "bestDropValue".equals(section[2])
							? formatCompactGp(score) + " gp"
							: score + ("eventCount".equals(section[2]) ? " events" : " deaths");
						if ("spoon".equals(section[1]))
						{
							suffix += " · " + optLong(player, "clogPetCount", 0) + " CLOG/PET";
						}
						if ("mostDeaths".equals(section[1]) && player.has("mostRecentDeath") && player.get("mostRecentDeath").isJsonObject())
						{
							JsonObject death = player.getAsJsonObject("mostRecentDeath");
							suffix += " · " + optString(death, "source", "recent death");
						}
						listPanel.add(buildHighlightCard("#" + rank++ + " " + name, suffix, "", colorForRsn(name)));
					}
					listPanel.add(Box.createVerticalStrut(6));
				}
				statusLabel.setText(code + " · " + optString(root, "range", "7d") + " leaderboard");
				listPanel.revalidate();
				listPanel.repaint();
			});
		}
		catch (Exception ex)
		{
			log.debug("SpoonWatch leaderboard fetch failed", ex);
			setStatus("Leaderboard offline / error");
		}
	}

	private JPanel buildHighlightCard(String title, String winner, String value, Color accent)
	{
		JPanel card = new JPanel();
		card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
		card.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		card.setBorder(BorderFactory.createCompoundBorder(
			BorderFactory.createMatteBorder(0, 3, 0, 0, accent),
			new EmptyBorder(7, 8, 7, 8)
		));
		JLabel t = new JLabel(title);
		t.setFont(boldFont(11));
		t.setForeground(accent);
		card.add(t);
		JLabel w = new JLabel(winner);
		w.setFont(boldFont(13));
		w.setForeground(Color.WHITE);
		card.add(w);
		JLabel v = new JLabel(value);
		v.setFont(regularFont(11));
		v.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
		card.add(v);
		Dimension pref = card.getPreferredSize();
		card.setMaximumSize(new Dimension(Integer.MAX_VALUE, pref.height));
		return card;
	}

	private List<LootGroup> groupEvents(JsonArray events)
	{
		List<LootGroup> out = new ArrayList<>();
		LootGroup current = null;
		for (JsonElement el : events)
		{
			if (!el.isJsonObject())
			{
				continue;
			}
			JsonObject ev = el.getAsJsonObject();
			String rsn = optString(ev, "rsn", "Unknown");
			String type = optString(ev, "type", optString(ev, "event_type", "EVENT"));
			String source = optString(ev, "source", "Unknown");
			long totalValue = extractTotalValue(ev);
			boolean isLoot = "LOOT".equalsIgnoreCase(type);
			if (current != null
				&& isLoot
				&& current.isLoot
				&& current.rsn.equals(rsn)
				&& current.source.equals(source))
			{
				current.kills++;
				current.totalValue += totalValue;
				appendItems(current.mergedItems, ev);
			}
			else
			{
				current = new LootGroup(rsn, type, source, isLoot, totalValue);
				appendItems(current.mergedItems, ev);
				out.add(current);
			}
		}
		return out;
	}

	private void appendItems(Map<Integer, ItemEntry> target, JsonObject ev)
	{
		JsonObject sourceObj = ev;
		if (ev.has("data") && ev.get("data").isJsonObject())
		{
			JsonObject dataObj = ev.getAsJsonObject("data");
			if (dataObj.has("items"))
			{
				sourceObj = dataObj;
			}
		}
		JsonArray itemsArr = null;
		if (sourceObj.has("items") && sourceObj.get("items").isJsonArray())
		{
			itemsArr = sourceObj.getAsJsonArray("items");
		}
		else if (ev.has("items") && ev.get("items").isJsonArray())
		{
			itemsArr = ev.getAsJsonArray("items");
		}
		else if (ev.has("items_json") && !ev.get("items_json").isJsonNull())
		{
			try
			{
				JsonElement parsed = gson.fromJson(ev.get("items_json").getAsString(), JsonElement.class);
				if (parsed != null && parsed.isJsonArray())
				{
					itemsArr = parsed.getAsJsonArray();
				}
			}
			catch (Exception ignored)
			{
			}
		}
		else if (ev.has("items") && ev.get("items").isJsonPrimitive() && ev.get("items").getAsJsonPrimitive().isString())
		{
			try
			{
				JsonElement parsed = gson.fromJson(ev.get("items").getAsString(), JsonElement.class);
				if (parsed != null && parsed.isJsonArray())
				{
					itemsArr = parsed.getAsJsonArray();
				}
			}
			catch (Exception ignored)
			{
			}
		}
		if (itemsArr == null)
		{
			return;
		}
		for (JsonElement itemEl : itemsArr)
		{
			if (!itemEl.isJsonObject())
			{
				continue;
			}
			JsonObject obj = itemEl.getAsJsonObject();
			int id = optInt(obj, "id", optInt(obj, "itemId", optInt(obj, "item_id", -1)));
			if (id <= 0)
			{
				continue;
			}
			String name = optString(obj, "name", "Item " + id);
			long qty = Math.max(1L, optLong(obj, "qty", optLong(obj, "quantity", 1L)));
			long value = optLong(obj, "value", 0L);
			ItemEntry entry = target.computeIfAbsent(id, k -> new ItemEntry(id, name));
			entry.qty += qty;
			entry.value += value;
		}
	}

	private void renderGroups(List<LootGroup> groups, String code, int shownCount, int rawCount)
	{
		SwingUtilities.invokeLater(() -> {
			if (disposed) { return; }
			listPanel.removeAll();
			if (groups.isEmpty())
			{
				JLabel empty = new JLabel("No events for " + code);
				empty.setFont(regularFont(12));
				empty.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
				empty.setBorder(new EmptyBorder(8, 4, 8, 4));
				listPanel.add(empty);
			}
			else
			{
				for (LootGroup group : groups)
				{
					listPanel.add(buildCard(group));
					listPanel.add(Box.createVerticalStrut(8));
				}
			}
			String scope = "ALL".equals(selectedRsn) ? "" : " [" + selectedRsn + "]";
			statusLabel.setText(code + scope + " (" + shownCount + "/" + rawCount + ")");
			listPanel.revalidate();
			listPanel.repaint();
		});
	}

	private Color accentFor(LootGroup group)
	{
		String t = group.type.toUpperCase(Locale.ROOT);
		if (t.contains("CLOG"))
		{
			return ACCENT_CLOG;
		}
		if (t.contains("PET"))
		{
			return ACCENT_PET;
		}
		if (t.contains("DEATH"))
		{
			return ACCENT_DEATH;
		}
		if (group.totalValue >= HIGH_VALUE_GP)
		{
			return ACCENT_HYPE;
		}
		return colorForRsn(group.rsn);
	}

	private JPanel buildCard(LootGroup group)
	{
		Color accent = accentFor(group);
		Color memberColor = colorForRsn(group.rsn);
		JPanel card = new JPanel(new BorderLayout());
		card.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		card.setBorder(BorderFactory.createMatteBorder(0, 3, 0, 0, accent));

		JPanel header = new JPanel();
		header.setLayout(new BoxLayout(header, BoxLayout.Y_AXIS));
		header.setBackground(ColorScheme.DARKER_GRAY_COLOR);
		header.setBorder(new EmptyBorder(6, 7, 5, 7));

		JPanel topLine = new JPanel(new BorderLayout(6, 0));
		topLine.setOpaque(false);
		String leftText = group.isLoot
			? (group.kills > 1 ? group.source + " x " + group.kills : group.source)
			: (group.source + " (" + group.type + ")");
		JLabel left = new JLabel(leftText);
		left.setFont(boldFont(12));
		left.setForeground(Color.WHITE);
		left.setMinimumSize(new Dimension(0, 0));
		topLine.add(left, BorderLayout.CENTER);

		if (group.totalValue > 0 || group.isLoot)
		{
			JLabel gpLabel = new JLabel(formatCompactGp(group.totalValue));
			gpLabel.setFont(boldFont(11));
			gpLabel.setForeground(group.totalValue >= HIGH_VALUE_GP ? ACCENT_HYPE : ColorScheme.LIGHT_GRAY_COLOR);
			gpLabel.setToolTipText(GP_FORMAT.format(group.totalValue) + " gp");
			topLine.add(gpLabel, BorderLayout.EAST);
		}
		header.add(topLine);

		JPanel subLine = new JPanel(new BorderLayout(6, 0));
		subLine.setOpaque(false);
		subLine.setBorder(new EmptyBorder(2, 0, 0, 0));
		JLabel rsnBadge = new JLabel(group.rsn);
		rsnBadge.setFont(boldFont(11));
		rsnBadge.setForeground(memberColor);
		rsnBadge.setMinimumSize(new Dimension(0, 0));
		subLine.add(rsnBadge, BorderLayout.CENTER);

		JLabel typeBadge = new JLabel(group.type.toUpperCase(Locale.ROOT));
		typeBadge.setFont(regularFont(10));
		typeBadge.setForeground(accent);
		subLine.add(typeBadge, BorderLayout.EAST);
		header.add(subLine);

		card.add(header, BorderLayout.NORTH);

		if (!group.mergedItems.isEmpty())
		{
			int itemCount = group.mergedItems.size();
			int rows = (int) Math.ceil(itemCount / (double) GRID_COLS);
			int totalSlots = rows * GRID_COLS;
			JPanel grid = new JPanel(new GridLayout(rows, GRID_COLS, 1, 1));
			grid.setBackground(ColorScheme.DARK_GRAY_COLOR);
			grid.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, ColorScheme.DARK_GRAY_COLOR));
			for (ItemEntry item : group.mergedItems.values())
			{
				grid.add(buildItemSlot(item));
			}
			for (int i = itemCount; i < totalSlots; i++)
			{
				JPanel filler = new JPanel();
				filler.setBackground(new Color(38, 38, 38));
				grid.add(filler);
			}
			card.add(grid, BorderLayout.CENTER);
		}
		else if (!group.isLoot)
		{
			JLabel sub = new JLabel(group.source);
			sub.setFont(regularFont(11));
			sub.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
			sub.setBorder(new EmptyBorder(0, 7, 6, 7));
			card.add(sub, BorderLayout.CENTER);
		}

		Dimension pref = card.getPreferredSize();
		card.setMaximumSize(new Dimension(Integer.MAX_VALUE, pref.height));
		return card;
	}

	private JLabel buildItemSlot(ItemEntry item)
	{
		String stackText = item.qty > 1 ? formatCompactQty(item.qty) : null;
		JLabel slot = new JLabel()
		{
			@Override
			protected void paintComponent(Graphics g)
			{
				super.paintComponent(g);
				if (stackText != null)
				{
					Graphics2D g2 = (Graphics2D) g.create();
					g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
					g2.setFont(boldFont(10));
					g2.setColor(Color.BLACK);
					g2.drawString(stackText, 4, 12);
					g2.setColor(Color.YELLOW);
					g2.drawString(stackText, 3, 11);
					g2.dispose();
				}
			}
		};
		slot.setHorizontalAlignment(JLabel.CENTER);
		slot.setVerticalAlignment(JLabel.CENTER);
		slot.setOpaque(true);
		slot.setBackground(new Color(42, 42, 42));
		Dimension slotSize = new Dimension(40, 36);
		slot.setPreferredSize(slotSize);
		slot.setMinimumSize(slotSize);
		slot.setMaximumSize(slotSize);
		slot.setToolTipText(item.name + " x " + GP_FORMAT.format(item.qty) + " (" + GP_FORMAT.format(item.value) + " gp)");
		int displayQty = (int) Math.min(item.qty, Integer.MAX_VALUE);
		AsyncBufferedImage img = itemManager.getImage(item.id, displayQty, false);
		if (img != null)
		{
			img.addTo(slot);
			img.onLoaded(() -> SwingUtilities.invokeLater(() -> {
				if (disposed) { return; }
				slot.setIcon(new ImageIcon(img));
				slot.revalidate();
				slot.repaint();
			}));
		}
		return slot;
	}

	private static String formatCompactQty(long qty)
	{
		if (qty >= 10_000_000L)
		{
			return (qty / 1_000_000L) + "M";
		}
		if (qty >= 1_000_000L)
		{
			return String.format(Locale.US, "%.1fM", qty / 1_000_000.0);
		}
		if (qty >= 100_000L)
		{
			return (qty / 1_000L) + "K";
		}
		if (qty >= 10_000L)
		{
			return String.format(Locale.US, "%.1fK", qty / 1_000.0);
		}
		return Long.toString(qty);
	}

	private static String formatCompactGp(long gp)
	{
		if (gp >= 1_000_000_000L)
		{
			return String.format(Locale.US, "%.2fB", gp / 1_000_000_000.0);
		}
		if (gp >= 1_000_000L)
		{
			return String.format(Locale.US, "%.2fM", gp / 1_000_000.0);
		}
		if (gp >= 100_000L)
		{
			return (gp / 1_000L) + "K";
		}
		return GP_FORMAT.format(gp);
	}

	private void openFeedInBrowser()
	{
		try
		{
			LinkBrowser.browse(serverUrl + "/feed");
			
		}
		catch (Exception ex)
		{
			log.debug("Failed to open /feed", ex);
		}
	}

	public void setStatus(String text)
	{
		if (disposed) { return; }
		SwingUtilities.invokeLater(() -> { if (!disposed) { statusLabel.setText(text); } });
	}

	private static long extractTotalValue(JsonObject ev)
	{
		if (ev.has("totalValue") && !ev.get("totalValue").isJsonNull())
		{
			return ev.get("totalValue").getAsLong();
		}
		if (ev.has("total_value") && !ev.get("total_value").isJsonNull())
		{
			return ev.get("total_value").getAsLong();
		}
		return 0L;
	}

	private static int optInt(JsonObject obj, String key, int fallback)
	{
		return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsInt() : fallback;
	}

	private static long optLong(JsonObject obj, String key, long fallback)
	{
		return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsLong() : fallback;
	}

	private static String optString(JsonObject obj, String key, String fallback)
	{
		return obj.has(key) && !obj.get(key).isJsonNull() ? obj.get(key).getAsString() : fallback;
	}

	private static final class LootGroup
	{
		final String rsn;
		final String type;
		final String source;
		final boolean isLoot;
		int kills = 1;
		long totalValue;
		final Map<Integer, ItemEntry> mergedItems = new LinkedHashMap<>();

		LootGroup(String rsn, String type, String source, boolean isLoot, long totalValue)
		{
			this.rsn = rsn;
			this.type = type;
			this.source = source;
			this.isLoot = isLoot;
			this.totalValue = totalValue;
		}
	}

	private static final class ItemEntry
	{
		final int id;
		final String name;
		long qty;
		long value;

		ItemEntry(int id, String name)
		{
			this.id = id;
			this.name = name;
		}
	}
}