# Burmese Recap App (Native Android)

Video တစ်ပုဒ်ကို မြန်မာ recap video အဖြစ် ဖုန်းပေါ်မှာတင် အစအဆုံး ပြောင်းပေးတဲ့ app။

```
Video ရွေး
  → 3/5/8 မိနစ် clip တွေခွဲ၊ 360p အသေးလုပ်ပြီး Gemini ပို့ (limit မထိအောင်)
  → မြင်ကွင်းအချိန်တွဲ မြန်မာ recap script (scene တစ်ခုကို 15-45s)
  → Edge TTS အသံ (Thiha / Nilar, speed + pitch ချိန်လို့ရ) မြင်ကွင်းတစ်ခုချင်း
  → မြင်ကွင်းတိုင်းရဲ့ ရုပ်ကို သူ့အသံအရှည်နဲ့ အတိအကျ speed ညှိပြီး ပေါင်း
  → 720p / 1080p MP4 (Movies/RecapApp)
```

## ရုပ်-အသံ ဘာလို့ ကိုက်လဲ

Script တစ်ပုဒ်လုံး တစ်ခါတည်း မရေးခိုင်းဘူး။ Gemini က မြင်ကွင်းတစ်ခုချင်းစီကို
အချိန် (start/end) နဲ့တွဲပြီး၊ script အရှည်ကိုလည်း မြင်ကွင်းအရှည်နဲ့ ကိုက်အောင်
(1 စက္ကန့် ≈ စာလုံး 8-9 လုံး) ရေးပေးတယ်။ TTS ကို မြင်ကွင်းတစ်ခုချင်း သီးသန့်ထုတ်ပြီး၊
နောက်ဆုံးပေါင်းတဲ့အခါ မြင်ကွင်းတိုင်းရဲ့ ရုပ် speed ကို သူ့အသံနဲ့ အတိအကျ ညှိတယ်။
အသံရှည်ရင် ရုပ်နှေးတယ်၊ အသံတိုရင် ရုပ်မြန်တယ်။ ဒါကြောင့် အစမှာကိုက်ပြီး
နောက်ပိုင်းလွဲသွားတာ မဖြစ်ဘူး။

## ဖုန်းဘာလို့ မလေးလဲ

- **FFmpeg မသုံးပါ** — Android hardware encoder (Media3 Transformer / MediaCodec)
  နဲ့ GPU scaling ပဲ သုံးတယ်။ CPU software encoding မရှိလို့ စက်မပူ၊ မြန်တယ်။
- Compose / AppCompat မပါလို့ APK သေးတယ် (dependency 4 ခုပဲ: Media3, OkHttp, Coroutines)။
- Gemini ပို့တဲ့ clip က 360p/15fps (~450kbps) — 5 မိနစ်ကို ~17MB ပဲ။
  Upload ပြီးရင် clip ဖိုင်ရော Gemini ဘက်က ဖိုင်ရော ဖျက်ပစ်တယ်။
- တစ်ချိန်မှာ တစ်ပိုင်းပဲ လုပ်တယ် (parallel မလုပ်ပါ) — RAM/CPU မစားဘူး။
- မူရင်း video ထက် resolution ပိုမထုတ်ပါ (480p source ကို 1080p upscale မလုပ်ပါ)။

## Gemini limit မထိအောင်

- Clip ခွဲပို့တယ် (default 5 မိနစ်)၊ clip ကြား 4 စက္ကန့် နားတယ်။
- 429 (quota) ထိရင် 20s → 45s → 90s → 150s စောင့်ပြီး အလိုအလျောက် ပြန်ကြိုးစားတယ်။
- **Resume**: ပြီးထားတဲ့ script / အသံအပိုင်းတွေကို သိမ်းထားပြီး ကျော်သွားတယ်။
  Quota ကုန်လို့ ရပ်သွားရင် နောက်နေ့ ပြန်နှိပ်ရုံနဲ့ ကျန်တဲ့နေရာက ဆက်လုပ်တယ်။
- Model ပြောင်းလို့ရတယ် — quota ထိရင် `gemini-2.5-flash-lite` က ပိုသက်သာတယ်။

## GitHub Actions နဲ့ APK ထုတ်နည်း

1. ဒီ project ကို GitHub repo တစ်ခုမှာ push လုပ်ပါ။
2. Repo → **Actions** tab → "Build Recap APK" workflow အလိုအလျောက် run ပါမယ်
   (push တိုင်း run တယ်၊ လက်နဲ့ run ချင်ရင် **Run workflow** နှိပ်ပါ)။
3. Run ပြီးရင် အောက်က **Artifacts** မှာ `BurmeseRecapApp-APK` ကို download လုပ်ပါ။
4. Zip ဖြည်ပြီး `BurmeseRecapApp.apk` ကို ဖုန်းမှာ install လုပ်ပါ
   (debug-signed မို့ တိုက်ရိုက် install ရပါတယ်)။

## Preview / Blur / စာတန်းထိုး

- Video ရွေးလိုက်တာနဲ့ **preview** ပေါ်လာမယ် — play/pause၊ ရစ်လို့ရတယ်။
- **Blur band** ကို preview ပေါ်မှာ လက်နဲ့ ဆွဲရွှေ့လို့ရတယ် (slider နဲ့လည်း ချိန်လို့ရ၊
  အမြင့်ပါ ချိန်လို့ရ)။ မူလစာတန်း (တရုတ်စာတန်း) နေရာပေါ် တင်ထားလိုက် —
  ထုတ်တဲ့အခါ အဲဒီနေရာကို GPU shader နဲ့ တကယ် blur လုပ်ပြီး ဖုံးပေးမယ်။
- **မြန်မာစာတန်းထိုး** ကိုလည်း ဆွဲရွှေ့လို့ရတယ်၊ စာလုံးအရွယ် ချိန်လို့ရတယ်။
  Script ကို cue အတိုလေးတွေခွဲပြီး အသံနဲ့ အချိန်ကိုက် ထည့်ထုတ်ပေးတယ်။
- Blur / စာတန်း တစ်ခုချင်း ပိတ်/ဖွင့် လို့ရတယ်။

## App သုံးနည်း

1. **Video ရွေးပါ** (ဖုန်းထဲက video ဖိုင်)။
2. **Gemini API key** ထည့်ပါ — [AI Studio](https://aistudio.google.com/apikey) ကနေ
   အခမဲ့ ရပါတယ်။ Key က ဖုန်းထဲမှာပဲ သိမ်းပြီး ဘယ်မှ မပို့ပါ (Gemini ကိုပဲ တိုက်ရိုက်)။
3. Clip အရှည်၊ output 720p/1080p၊ အသံ (Thiha/Nilar)၊ speed/pitch ချိန်ပါ။
   **🔊 အသံစမ်း** နဲ့ အရင် နားထောင်လို့ရတယ်။
4. **▶ အစအဆုံး** နှိပ်ရုံနဲ့ ပြီးတဲ့အထိ လုပ်ပေးမယ်။ ဒါမှမဟုတ်
   1) Script → ပြင် → 2) အသံ → 3) Video ဆိုပြီး အဆင့်လိုက် လုပ်လို့ရတယ်။
5. Script ပြင်ရင် `[[အပိုင်း 1-3 | 00:04:20-00:04:55]]` marker လိုင်းတွေကို မဖျက်ပါနဲ့ —
   အဲဒါက မြင်ကွင်းအချိန်တွေပါ။ စာရှည်လွန်းရင် ရုပ် speed မြန်သွားမယ်၊
   တိုလွန်းရင် ရုပ်နှေးသွားမယ် (log မှာ x0.85 စသဖြင့် ပြပေးတယ်)။
6. ပြီးရင် video က **Gallery → Movies/RecapApp** ထဲမှာ ရှိမယ်။

အလုပ်က foreground service နဲ့ run လို့ screen ပိတ်ထားလည်း၊ app ကနေ
ထွက်သွားလည်း ဆက်လုပ်နေမယ်။ Notification မှာ progress ပြတယ်။

## မှတ်ချက်များ

- Edge TTS က Microsoft ရဲ့ read-aloud endpoint ကို သုံးတာပါ (edge-tts tool နဲ့
  အတူတူပဲ)။ Microsoft က ပိတ်လိုက်ရင် အသံအဆင့် ကျရှုံးနိုင်ပါတယ်။
- မူရင်း video အသံကို ဖျောက်ထားပါတယ် — narration ပဲ ကြားရမယ်။
- Project data (script/အသံအပိုင်းများ) က
  `Android/data/com.yoon.recapapp/files/projects/` ထဲမှာ ရှိပါတယ်။

## Tech

Kotlin, minSdk 29, targetSdk 36, Media3 Transformer 1.9.0, OkHttp, Coroutines.
No Compose, no AppCompat, no FFmpeg.
