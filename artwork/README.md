# 日落唱片

![日落唱片](record-horizon.png)

专辑没有封面时，Android、播放通知和网页会显示这张图。检测到曲目内嵌封面后会自动替换。客户端使用 `album_fallback.webp` 和 `web/cover.webp`，保留 PNG 作原稿。

![桌面图标](launcher.png)

桌面图标以更少的曲线重绘唱片和水波，让小尺寸也能辨认。Android 自适应图标的前景、背景及传统尺寸与网页标记同源。可用 `tools/make-icons.js` 重新生成图标。

## 封面生成记录

原稿使用 Codex 内置图像生成工具生成。下方是实际提示词。

> Use case: stylized-concept. A single square album sleeve illustration for a premium personal music player, 1:1 full-bleed original artwork. A huge dark pine green vinyl record rises halfway like a setting sun behind overlapping undulating emerald and seafoam waves. The orange-apricot round center label of the record is the glowing sun on the horizon, with a tiny central spindle hole. Concentric record grooves in fine arcs, curves reflected as rhythmic shapes in the water. Two tiny ink birds in the warm ivory sky. Great simple composition at small size, calm serene, gentle grain like a vintage screen print on fine paper, Japanese jazz festival poster sensibility, crisp graphic shapes with deliberate negative space and a warm subtle glow. Restrained palette of very dark petrol green, malachite, pale mint, apricot orange and light cream. No writing, no lettering, no borders, no frame, no watermark, no mockup, no sleeves or case shown, no UI. The picture itself fills all four edges.
