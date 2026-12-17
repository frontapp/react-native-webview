package com.reactnativecommunity.webview.events

import com.facebook.react.bridge.WritableMap
import com.facebook.react.uimanager.events.Event

class TopKeyboardContentEvent(surfaceId: Int, viewId: Int, private val mEventData: WritableMap) :
  Event<TopKeyboardContentEvent>(surfaceId, viewId) {
  companion object {
    const val EVENT_NAME = "topKeyboardContent"
  }

  override fun getEventName(): String = EVENT_NAME

  override fun canCoalesce(): Boolean = false

  override fun getEventData(): WritableMap = mEventData
}
