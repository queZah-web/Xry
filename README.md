# XRY Mob ESP

ريسورس باك Bedrock ‏(1.26.70+) يكشف الوحوش من خلف الجدران، مع صندوق ثلاثي الأبعاد وعدّاد دم.

الملف الجاهز: [`dist/XRY-Mob-ESP.mcpack`](dist/XRY-Mob-ESP.mcpack)

![محاكاة للأوضاع: Monsters ثم Clean ثم Chams](preview.png)

*الصورة محاكاة خارج اللعبة، وليست لقطة من ماينكرافت.*

## الأوضاع

| المجلد | الوصف |
|---|---|
| `monsters` | الوحوش + صندوق + دم (الأساسي) |
| `all` | كل الكائنات، حتى الحيوانات والقرويين |
| `clean` | الوحوش فقط، بدون صندوق |
| `chams` | الوحوش بلون صلب، وهو البديل إذا ما اشتغل `monsters` على جهاز معين |

ألوان الصندوق: أحمر = وحش، أخضر = كريبر، بنفسجي = زعيم أو خطر جداً، برتقالي = محايد، أزرق = مسالم.
الأعمدة = الدم: أخضر فوق 60%، أصفر فوق 30%، أحمر أقل.

## التركيب على السيرفر (BDS)

1. غيّر امتداد `.mcpack` إلى `.zip` وفكّه داخل `resource_packs/XRY-Mob-ESP/`.
2. في `worlds/<اسم العالم>/world_resource_packs.json`:

```json
[{ "pack_id": "7c0f4b1e-5a0d-4d39-9f5e-2b8c61d7a401", "version": [1, 0, 0], "subpack": "monsters" }]
```

3. في `server.properties` ضع `texturepack-required=true` حتى ينزل لكل اللاعبين، ثم أعد تشغيل السيرفر.

## الحدود

- اللعبة ترسم فقط الوحوش التي يرسلها السيرفر، فالمدى يتبع `tick-distance` ومسافة عرض الكائنات عند اللاعب.
- أي باك آخر يعدّل نفس الوحوش يتعارض معه؛ ضع هذا الباك فوقه.
- اللاعبون غير مشمولين.

## البناء

```sh
git clone --depth 1 -b v1.26.70.3 https://github.com/Mojang/bedrock-samples samples
python3 tools/build.py samples && python3 tools/check.py samples
```

عند أي تعديل ارفع `VERSION` في `tools/build.py` حتى يحمّل اللاعبون النسخة الجديدة.
