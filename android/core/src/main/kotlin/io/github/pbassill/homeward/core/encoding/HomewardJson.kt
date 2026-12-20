package io.github.pbassill.homeward.core.encoding

import kotlinx.serialization.json.Json

/** The one JSON configuration for the wire and for stored files. Unknown members are ignored. */
val HomewardJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}
