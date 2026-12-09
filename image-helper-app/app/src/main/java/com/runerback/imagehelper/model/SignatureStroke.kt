package com.runerback.imagehelper.model

import androidx.compose.ui.geometry.Offset

data class SignatureStroke(
    val id: String,
    /** canvas (screen-px) coordinates */
    val points: List<Offset>,
    val strokeWidth: Float
)
