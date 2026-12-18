package io.github.mangi.nexo.agent.phone

object PhoneOperationCatalog {
    private val reads =
        setOf(
            "get_night_light",
            "get_mobile_data",
            "get_hotspot",
            "list_calendars",
            "read_calendar_event",
            "search_calendar_events",
            "list_alarms",
            "read_note",
        )
    val writes =
        setOf(
            "set_night_light",
            "set_mobile_data",
            "set_hotspot",
            "set_sound_mode",
            "create_calendar_event",
            "create_calendar_events",
            "update_calendar_event",
            "delete_calendar_event",
            "set_alarm",
            "update_alarm_time",
            "set_alarm_enabled",
            "delete_alarm",
            "create_note",
            "delete_note",
        )
    val tools = reads + writes + NativePersonalQueries.sources.keys
}
