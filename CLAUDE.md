# PcQuickShare: notes for agents

- Never run `m`/`lunch`/Soong here. `tools/typecheck.sh` (aprotoc + kotlinc against a previous build) only
  when the owner allows compiling. No tests in this project.
- Off by default (opt-in): nothing listens or advertises until the person picks "Everyone nearby for 10
  minutes" (`Settings.Secure pc_quickshare_visible_until`, epoch ms, 0 = off). Never in the headless system
  user, never where Google's Quick Share answers (`core/Visibility.kt` Availability).
- Receiver safety rules are in the README; keep them: no write before consent, only announced payload ids,
  sanitized names, enforced sizes, bandwidth upgrades ignored, 5 MiB frames, 4 incoming connections.
- UKEY2/D2D come from AOSP beto-rust (`ukey2_jni`, `libukey2_jni.so` in /system/lib64). Protos come from
  `external/nearby` (fork of google/nearby, branch `pc`, only an Android.bp added). rquickshare is GPL-3.0:
  read it, never copy from it (this app is Apache-2.0).
- Stage -> handler maps and frame type -> handler maps, no if/else chains. Names start with an English
  verb or prefix.
- UI text: English in `res/values`, pt-BR in `res/values-pt`; what happened and what to do, no em dash,
  no design explanations.
- README in English ending with Credits. Commits: no AI attribution lines.
