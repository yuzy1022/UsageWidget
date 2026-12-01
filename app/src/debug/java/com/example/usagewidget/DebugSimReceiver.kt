package com.example.usagewidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.usagewidget.widget.UsageWidget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * 디버그 전용 가짜 유심 교체.
 *   adb shell am broadcast -a com.example.usagewidget.DEBUG_SIM -n com.example.usagewidget/.DebugSimReceiver \
 *       --ei subId 99 --es name docomo --es country JP
 *   (--ez clear true 로 원래 유심으로 복귀)
 */
class DebugSimReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val p = context.getSharedPreferences(SimTracker.DEBUG_PREFS, Context.MODE_PRIVATE).edit()
        if (intent.getBooleanExtra("clear", false)) p.clear()
        else p.putInt("subId", intent.getIntExtra("subId", 99))
            .putString("name", intent.getStringExtra("name"))
            .putString("country", intent.getStringExtra("country"))
        p.commit()
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                SimTracker.sync(context)
                UsageWidget.refreshAll(context)
            } finally {
                pending.finish()
            }
        }
    }
}
