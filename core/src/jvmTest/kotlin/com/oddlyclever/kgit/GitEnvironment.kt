package com.oddlyclever.kgit

/**
 * Keeps git from tidying the repository in the background once a command is done, as fetching, merging and committing
 * start it: a check of the repository straight after would meet packs it is halfway through replacing.
 */
internal fun MutableMap<String, String>.withoutMaintenance() {
    val count = this["GIT_CONFIG_COUNT"]?.toInt() ?: 0
    this["GIT_CONFIG_KEY_$count"] = "maintenance.auto"
    this["GIT_CONFIG_VALUE_$count"] = "false"
    this["GIT_CONFIG_COUNT"] = "${count + 1}"
}
