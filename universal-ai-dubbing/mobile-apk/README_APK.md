# Android APK — YouTube UZ AI (To'liq Google Akkauntli Qobiq Ilova)

Ushbu papkada **haqiqiy `https://m.youtube.com`** ni ochadigan (o'z Google akkauntingiz, obunalaringiz, ko'rilganlar tarixingiz, izohlar va Shorts to'liq ishlaydi) hamda burchakda **`🇺🇿 Tarjima`** suzuvchi boshqaruvi, ekran o'chiq holatda fon audiosi (`MediaPlaybackService` + `WAKE_LOCK`) va `Share Intent` qo'shilgan Android ilova joylashgan.

## 1. 1 bosishda `.apk` yig'ish (GitHub Actions — Android Studio shart emas)
1. Loyihani GitHub'ga yuklang (`git push`).
2. GitHub'da **Actions → Build Android APK (YouTube UZ AI) → Run workflow** bosing.
3. ~90 soniyadan keyin **Artifacts** bo'limidan **`YouTube-UZ-AI-v3-APK`** (`app-debug.apk`) ni telefoningizga yuklab o'rnating!

## 2. Ilovani 24/7 Serverga ulash (Hugging Face Spaces — 100% bepul)
1. `huggingface.co` da yangi **Space** (SDK: **Docker / Blank**) yarating va loyihani yuklang.
2. **Settings → Secrets** ga `GEMINI_API_KEY` va `GROQ_API_KEY` kiriting.
3. Tayyor `https://<sizning-space>.hf.space` manzilini Android ilovadagi burchak **`🇺🇿 Tarjima → ⚙️ Server sozlamalari`** ga yozib saqlang.

## 3. Lokal kompyuterda darhol Wi-Fi orqali sinash
Telefoningizda burchakdagi **Server URL** ga kompyuteringiz IP manzilini (`http://<KOMPYUTER_IP>:8000`) va `ADMIN-2026` ni kiriting.
