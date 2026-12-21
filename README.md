# ממיר לווצאפ

אפליקציית אנדרואיד שממירה הקלטות (OGG/Opus ועוד) לקובץ M4A שכל טלפון פותח, תמיד מתחת ל-16 מגה – מגבלת השליחה של ווצאפ.

- משתפים הקלטה מכל אפליקציה ← "ממיר לווצאפ" ← ההמרה מתחילה לבד ← "שלח בווצאפ".
- האיכות נבחרת לפי אורך ההקלטה (עד 64 kbps); הקלטה ארוכה מאוד מתחלקת לחלקים.
- ההמרה נעשית בטלפון עצמו (MediaCodec), בלי אינטרנט.

כל דחיפה ל-`main` בונה APK ב-GitHub Actions ומפרסמת אותו ב-Release בשם `latest`:
https://github.com/motiregev/audio-to-whatsapp/releases/download/latest/audio-to-whatsapp.apk
