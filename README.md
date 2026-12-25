# DivePilot 🪂

Skydive-ধাঁচের Android voice/screen agent: কথা বলুন বা লিখুন, app screen দেখে
tap, type, scroll করে — প্রতিটা tap-এর আগে জায়গাটা ring দিয়ে দেখায় (annotation),
টাকা/পাঠানো/মোছা/login-এর মতো sensitive কাজে আগে অনুমতি চায়, আর যেকোনো সময়
STOP করা যায় (bubble long-press, কাজ চলার সময় bubble tap, বা STOP বাটন)।

## কীভাবে চলে
1. **Accessibility service** — tap/long-press/swipe gesture, focused field-এ type,
   back/home, screen-এর visible text grounding।
2. **MediaProjection** — foreground service দিয়ে screenshot (Android 14+ নিয়ম মেনে)।
3. **Vision model** — screenshot + goal পাঠিয়ে JSON action নেয়
   (OpenAI-compatible `/chat/completions`, normalized 0–1000 coordinates)।
4. **Overlay** — draggable bubble (tap = কথা বলুন, long-press = STOP),
   status pill, animated mouse pointer (glide + click ripple), target annotation, approval card।
   Pen annotation: tap-এর জায়গা কলমের দাগে গোল করে দেখায়; Gemini Live
   `annotate_screen` দিয়ে freehand pen stroke-ও আঁকতে পারে (click-through)।
5. **Voice** — SpeechRecognizer (bn-BD) + TextToSpeech উত্তরে।
6. **এক ট্যাপে শুরু** — Quick Settings tile আর home-screen widget, দুটোই
   এক চাপে ভয়েস শুরু করে (lock screen-এ mic চালু হয় না)।

## Free model preset
- Gemini Flash-Lite (সেরা free quota) — Google AI Studio free key
- Gemini Flash (কঠিন screen)
- Groq Qwen Vision (দ্রুত)
- OpenRouter Gemma free
- Custom OpenAI-compatible base URL + model

API key ফোনে Android Keystore দিয়ে AES-GCM encrypted থাকে; APK-তে কোনো key নেই।

## Safety
- Sensitive action (pay/send/delete/login/password/OTP/install/permission) = approval gate
- Password/OTP/PIN field-এ কখনো নিজে type করে না; password text provider-এও যায় না
- Approval gate আসল বাটনের লেখা (hit-test) দেখে সিদ্ধান্ত নেয়, শুধু model-এর কথায় নয়; 60s-এ অনুমতি না পেলে deny
- "প্রতিটা tap-এর আগে অনুমতি" option
- Max steps limit, interrupt সবসময়
- Screenshot শুধু আপনার বেছে নেওয়া provider-এ যায়; banking/password screen-এ চালাবেন না
- Gemini free tier-এ Google content review করতে পারে

## সীমা (সৎ কথা)
Android-এর accessibility সীমার কারণে desktop Skydive-এর হুবহু হবে না:
কিছু app (banking, DRM video) screenshot block করে, gesture সব জায়গায় কাজ নাও
করতে পারে, আর model ভুল জায়গায় tap করতে পারে — তাই annotation + approval gate।


## Gemini Live voice (default) + API failover
- Voice default is full Gemini Live conversation (`gemini-4-live`, editable in app;
  session resumption/reconnect across the ~10 min connection limit).
  Mic audio streams to Google; spoken Bengali replies, barge-in, tool call
  `run_phone_task` into the existing screenshot agent loop. Approval card and OTP/password protections are unchanged — Live cannot approve.
  Bubble long-press / STOP stops the task AND the Live mic; bubble tap mutes/unmutes.
- Without a Gemini key / if Live fails: bn-BD recognizer + TTS fallback.
- Failover: selected lane first, then Gemini Flash-Lite → Gemini Flash →
  Groq Qwen → OpenRouter Gemma (lanes with keys only). 429/401/403/404/5xx/
  network failures cool the lane down and switch provider/model/key.
  Keys are Keystore-encrypted on the phone, never in the APK.

## Providers, bulk keys, API test
- Best free vision lanes (Dec 2026 verified): Gemini 3.5 Flash-Lite / 3.8 Flash /
  4 Hydrogen / 3.6 Flash / 3.1 Flash-Lite, Groq Qwen3.8-27B, OpenRouter
  Gemma 4 31B :free + Nemotron 3.5 Super VL :free, SambaNova Gemma 4,
  NVIDIA Nemotron 3.5 Super VL, Z.ai GLM-4.6V-Flash.
- Bulk upload: paste many keys, one per line; auto-detect by prefix or
  `provider:key`. Pools are Keystore-encrypted; failover rotates
  provider → model → key with cooldowns.
- "Test all" pings every lane and reports each result in the log.
- Approval only for payment-type/irreversible actions (pay/buy/order/send/
  delete/install/post...). Entering any app, OK/Continue/Allow/login never
  gate. OTP/password typing remains blocked.

## Training mode
- Start/stop in app or by voice ("training scan শুরু করো" via Gemini Live tool,
  or typed/spoken goal). Background scan records clicked element labels +
  normalized centres per app and screen-structure snapshots (labels only).
- Privacy: no passwords/OTP/PIN, no typed/private text, no screenshot images,
  long digit runs and emails filtered out.
- Learned locations are fed back into the agent prompt for faster, grounded taps.
- Saved in-app (`divepilot-training.json`); optional GitHub upload to
  `training/divepilot-training.json` in a user-chosen repo with user token
  (Keystore-encrypted).
- Floating bubble/icon is hidden by default (toggle in app); STOP remains via
  notification STOP action, in-app STOP, and voice "থামো".

## Skydive-on-Android feasibility (researched 2026-12-20)
Possible: realtime voice (Gemini Live), screen seeing (MediaProjection +
accessibility element tree), tap/type/swipe/back/home (accessibility gestures),
overlay pointer/annotation, approval gates, interrupt, app launching, training.
Android limits (cannot be bypassed without root): FLAG_SECURE screens
(banking/DRM) capture black; biometric prompts cannot be spoofed; MediaProjection
needs per-session user consent (Android 14+ single-use token, FGS type required,
single-app capture option); background microphone FGS cannot start from
background on Android 14+ (start Live while app is foreground); games/canvas/
Flutter-without-semantics expose little accessibility tree (screenshot+vision
fallback); sideloaded accessibility may need restricted-settings allowance.
So: near-Skydive for normal apps, not exact parity on secure/biometric screens.
minSdk 24 (Android 7+) for old phones; APK stays lightweight (~250KB).

## Long-running / background voice
- `AgentService` foreground service (specialUse) + partial wake lock
  (2h cap, heartbeat re-acquire) while a task, Gemini Live, or training
  scan runs; notification STOP works even if the activity is destroyed.
  Live/task session is retained across activity recreation; only an
  explicit finish stops it.
- Gemini Live: WebSocket ping (20s), unlimited reconnect with capped
  backoff (1s→30s) + session resumption once established, audio-focus
  request, dead-socket detection on mic send failure triggers reconnect.
- Battery: Setup checks/requests battery-optimization exemption and
  shows Samsung guidance (Never sleeping apps, Unrestricted, recents lock).
- Checkpoint/resume: goal + step + action history saved after every step
  (private prefs, no screenshots/passwords). Interrupted tasks offer
  Resume from the next step with a fresh budget; resume re-observes the
  screen and approval gates still apply. Done/STOP clears it.
  MediaProjection consent cannot survive process death — re-allow
  Screen once after a kill, then Resume.
