package com.novainc.agt.ui

import android.content.Context
import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CoroutineScope

private fun Context.activity(): ComponentActivity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is ComponentActivity) return current
        current = current.baseContext
    }
    return current as? ComponentActivity
}

/** Run a refresh loop only while its activity is visible.
 * A stopped activity keeps its composition, so a plain
 * launched effect kept refreshing screens in the dark with
 * no reader. This gate cancels the loop below started and
 * runs it again when the owner returns. */
@Composable
fun VisibleLaunchedEffect(
    vararg keys: Any?,
    block: suspend CoroutineScope.() -> Unit
) {
    val context = LocalContext.current
    val activity = remember(context) { context.activity() }
    LaunchedEffect(activity, *keys) {
        val owner = activity
        if (owner == null) {
            block()
        } else {
            owner.lifecycle.repeatOnLifecycle(
                Lifecycle.State.STARTED
            ) {
                block()
            }
        }
    }
}
