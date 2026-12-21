# ממיר לווצאפ

אפליקציית אנדרואיד שממירה הקלטות (OGG/Opus ועוד) לקובץ M4A שכל טלפון פותח, תמיד מתחת ל-16 מגה – מגבלת השליחה של ווצאפ.

- משתפים הקלטה מכל אפליקציה ← "ממיר לווצאפ" ← ההמרה מתחילה לבד ← "שלח בווצאפ".
- האיכות נבחרת לפי אורך ההקלטה (64 עד 16 kbps); עד כשעתיים זה קובץ אחד, ומעבר לזה ההקלטה מתחלקת לחלקים.
- ההמרה נעשית בטלפון עצמו (MediaCodec), בלי אינטרנט.

כל דחיפה ל-`main` בונה APK ב-GitHub Actions ומפרסמת אותו ב-Release בשם `latest`:
https://github.com/motiregev/audio-to-whatsapp/releases/download/latest/audio-to-whatsapp.apk

## זיהוי ופענוח

האפליקציה מזהה לבד את סוג הקובץ. קובצי Ogg/Opus (מה שרוב אפליקציות ההקלטה מייצרות) מפוענחים בתוך האפליקציה בעזרת [Concentus](https://github.com/lostromb/concentus) – מימוש Java של Opus (רישיון BSD, ראו `android/app/src/main/java/org/concentus/LICENSE-concentus.txt`), וזה מהיר בהרבה. כל סוג אחר (MP3, M4A, WAV, AMR, FLAC, סרטונים…) עובר דרך המפענח של אנדרואיד. אם הפענוח המהיר נכשל, ההמרה חוזרת אוטומטית לדרך הרגילה.
