package com.farid.divepilot

/**
 * Skyfall-style voice/bubble state machine (pure Kotlin).
 *
 * The floating bubble is the user's always-visible handle on the agent:
 * tap = talk, long-press = stop. This machine gives that bubble an explicit,
 * testable state (listening / working / speaking / confirm / paused / done /
 * error) with Bengali status strings, instead of ad-hoc status text.
 * OverlayController renders it; AgentEngine drives it.
 */

enum class BubbleState {
    IDLE, LISTENING, WORKING, SPEAKING, CONFIRM, PAUSED, DONE, ERROR
}

enum class BubbleEvent {
    TAP_TO_TALK,
    VOICE_HEARD,
    WORK_STARTED,
    SPEAK_STARTED,
    SPEAK_FINISHED,
    CONFIRM_NEEDED,
    CONFIRMED,
    REJECTED,
    PAUSE_REQUESTED,
    RESUME_REQUESTED,
    STOP_REQUESTED,
    FINISHED,
    FAILED,
    RESET
}

object SkyfallBubble {
    const val STOP_LABEL_BN = "থামাও"
    const val PAUSE_LABEL_BN = "বিরতি"
    const val RESUME_LABEL_BN = "চালিয়ে যাও"
    const val CONFIRM_LABEL_BN = "নিশ্চিত করুন"
    const val CANCEL_LABEL_BN = "বাতিল"

    fun statusBn(state: BubbleState): String = when (state) {
        BubbleState.IDLE -> "প্রস্তুত — কথা বলতে ট্যাপ করুন"
        BubbleState.LISTENING -> "শুনছি… বলুন"
        BubbleState.WORKING -> "কাজ করছি…"
        BubbleState.SPEAKING -> "বলছি…"
        BubbleState.CONFIRM -> "আপনার অনুমতি লাগবে"
        BubbleState.PAUSED -> "বিরতি — চালিয়ে যেতে ট্যাপ করুন"
        BubbleState.DONE -> "হয়ে গেছে"
        BubbleState.ERROR -> "সমস্যা হয়েছে — আবার চেষ্টা করুন"
    }

    /** Short glyph shown inside the bubble for each state. */
    fun glyph(state: BubbleState): String = when (state) {
        BubbleState.IDLE -> "🪂"
        BubbleState.LISTENING -> "🎙"
        BubbleState.WORKING -> "⏳"
        BubbleState.SPEAKING -> "🔊"
        BubbleState.CONFIRM -> "❓"
        BubbleState.PAUSED -> "⏸"
        BubbleState.DONE -> "✅"
        BubbleState.ERROR -> "⚠️"
    }

    fun contentDescriptionBn(state: BubbleState): String =
        "DivePilot বাবল: ${statusBn(state)}। কথা বলতে ট্যাপ করুন, থামাতে চেপে ধরে রাখুন।"

    /** Stop control is offered while the agent is actively doing something. */
    fun showsStop(state: BubbleState): Boolean = state in setOf(
        BubbleState.LISTENING, BubbleState.WORKING,
        BubbleState.SPEAKING, BubbleState.CONFIRM
    )

    fun showsResume(state: BubbleState): Boolean = state == BubbleState.PAUSED

    /**
     * Deterministic transitions. Unknown/invalid (state,event) pairs keep the
     * current state rather than jumping somewhere surprising; STOP and RESET
     * always land in a safe resting state.
     */
    fun transition(state: BubbleState, event: BubbleEvent): BubbleState {
        if (event == BubbleEvent.RESET) return BubbleState.IDLE
        if (event == BubbleEvent.STOP_REQUESTED) return BubbleState.PAUSED
        if (event == BubbleEvent.FAILED) return BubbleState.ERROR
        return when (state) {
            BubbleState.IDLE -> when (event) {
                BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING
                BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                BubbleEvent.SPEAK_STARTED -> BubbleState.SPEAKING
                BubbleEvent.CONFIRM_NEEDED -> BubbleState.CONFIRM
                else -> state
            }
            BubbleState.LISTENING -> when (event) {
                BubbleEvent.VOICE_HEARD, BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                BubbleEvent.SPEAK_STARTED -> BubbleState.SPEAKING
                BubbleEvent.CONFIRM_NEEDED -> BubbleState.CONFIRM
                BubbleEvent.PAUSE_REQUESTED -> BubbleState.PAUSED
                else -> state
            }
            BubbleState.WORKING -> when (event) {
                BubbleEvent.SPEAK_STARTED -> BubbleState.SPEAKING
                BubbleEvent.CONFIRM_NEEDED -> BubbleState.CONFIRM
                BubbleEvent.PAUSE_REQUESTED -> BubbleState.PAUSED
                BubbleEvent.FINISHED -> BubbleState.DONE
                BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING // voice steering
                else -> state
            }
            BubbleState.SPEAKING -> when (event) {
                // A confirm raised while speaking must not be swallowed:
                // it wins immediately, and speech finishing afterwards
                // must not drop the bubble out of CONFIRM.
                BubbleEvent.CONFIRM_NEEDED -> BubbleState.CONFIRM
                BubbleEvent.SPEAK_FINISHED -> BubbleState.IDLE
                BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING // barge-in
                BubbleEvent.PAUSE_REQUESTED -> BubbleState.PAUSED
                BubbleEvent.FINISHED -> BubbleState.DONE
                else -> state
            }
            BubbleState.CONFIRM -> when (event) {
                BubbleEvent.SPEAK_STARTED -> BubbleState.SPEAKING
                BubbleEvent.CONFIRMED -> BubbleState.WORKING
                BubbleEvent.REJECTED -> BubbleState.PAUSED
                BubbleEvent.PAUSE_REQUESTED -> BubbleState.PAUSED
                else -> state
            }
            BubbleState.PAUSED -> when (event) {
                BubbleEvent.RESUME_REQUESTED, BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING
                BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                else -> state
            }
            BubbleState.DONE -> when (event) {
                BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING
                BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                BubbleEvent.SPEAK_STARTED -> BubbleState.SPEAKING
                else -> state
            }
            BubbleState.ERROR -> when (event) {
                BubbleEvent.TAP_TO_TALK -> BubbleState.LISTENING
                BubbleEvent.WORK_STARTED -> BubbleState.WORKING
                else -> state
            }
        }
    }
}

/** Small stateful wrapper OverlayController can hold. */
class BubbleStateMachine(initial: BubbleState = BubbleState.IDLE) {
    var state: BubbleState = initial
        private set

    // Speaking is an overlay on working/confirm: when TTS finishes, return
    // to the state speech interrupted instead of dropping to IDLE mid-task.
    private var preSpeakState: BubbleState? = null

    fun onEvent(event: BubbleEvent): BubbleState {
        if (event == BubbleEvent.SPEAK_STARTED &&
            state in setOf(BubbleState.WORKING, BubbleState.CONFIRM)
        ) {
            preSpeakState = state
        }
        if (event == BubbleEvent.CONFIRM_NEEDED) preSpeakState = null
        val savedPreSpeak = preSpeakState
        state = if (event == BubbleEvent.SPEAK_FINISHED &&
            state == BubbleState.SPEAKING && savedPreSpeak != null
        ) {
            preSpeakState = null
            savedPreSpeak
        } else {
            if (event != BubbleEvent.SPEAK_STARTED) preSpeakState = null
            SkyfallBubble.transition(state, event)
        }
        return state
    }

    fun set(next: BubbleState): BubbleState {
        state = next
        return state
    }
}
