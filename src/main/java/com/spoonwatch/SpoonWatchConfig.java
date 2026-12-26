package com.spoonwatch;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
@ConfigGroup("spoonwatch")
public interface SpoonWatchConfig extends Config
{
    @ConfigItem(
        keyName = "serverNotice",
        name = "Data Notice",
        description = "SpoonWatch sends in-game RSN, loot item IDs/quantities, deaths, and collection log events to your configured server using your group-scoped API token.",
        position = 0
    )
    default String serverNotice()
    {
        return "Sends RSN + drop/death data to your group server.";
    }
    @ConfigItem(
        keyName = "serverUrl",
        name = "Server URL",
        description = "SpoonWatch base URL (or /events URL); HTTPS required except localhost.",
        position = 1
    )
    default String serverUrl()
    {
        return "http://localhost:8000/events";
    }
    @ConfigItem(
        keyName = "groupCode",
        name = "Group Code",
        description = "Group identifier assigned by your SpoonWatch server. This is not an authentication credential; use the API Token below.",
        secret = true,
        position = 2
    )
    default String groupCode()
    {
        return "";
    }
    @ConfigItem(
        keyName = "apiToken",
        name = "API Token",
        description = "Bearer token issued for your SpoonWatch group. Keep this private; it is sent only to your configured server.",
        secret = true,
        position = 3
    )
    default String apiToken()
    {
        return "";
    }
    @ConfigItem(
        keyName = "syncEnabled",
        name = "Enable Sync",
        description = "Toggle sending events to your group feed.",
        position = 4
    )
    default boolean syncEnabled()
    {
        return true;
    }
    @ConfigItem(
        keyName = "minValue",
        name = "Minimum GP Value",
        description = "Only sync loot drops worth at least this much GP (0 = sync everything).",
        position = 5
    )
    default int minValue()
    {
        return 0;
    }
}
