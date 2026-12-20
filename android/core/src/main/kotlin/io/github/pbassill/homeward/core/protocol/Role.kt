package io.github.pbassill.homeward.core.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Role {
    @SerialName("parent") PARENT,
    @SerialName("child") CHILD,
}
