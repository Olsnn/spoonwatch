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
        description = "SpoonWatch sends in-game RSN, loot item IDs/quantities, deaths, and collection log events to a third-party server scoped by your Group Code.",
        position = 0
    )
    default String serverNotice()
    {
        return "Sends RSN + drop/death data to your group server.";
    }
    @ConfigItem(
        keyName = "serverUrl",
        name = "Server URL",
        description = "URL of your SpoonWatch backend /events endpoint.",
        position = 1
    )
    default String serverUrl()
    {
        return "http://localhost:8000/events";
    }
    @ConfigItem(
        keyName = "groupCode",
        name = "Group Code",
        description = "Shared secret code for your Ironman group.",
        secret = true,
        position = 2
    )
    default String groupCode()
    {
        return "";
    }
    @ConfigItem(
        keyName = "syncEnabled",
        name = "Enable Sync",
        description = "Toggle sending events to your group feed.",
        position = 3
    )
    default boolean syncEnabled()
    {
        return true;
    }
    @ConfigItem(
        keyName = "minValue",
        name = "Minimum GP Value",
        description = "Only sync loot drops worth at least this much GP (0 = sync everything).",
        position = 4
    )
    default int minValue()
    {
        return 0;
    }
}
