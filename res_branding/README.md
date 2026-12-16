# Premier Cut — App Icon & Brand Mark

New visual identity for the app icon (replaces the old 3D scissor/play-clapper artwork).

## Concept

A single, minimalist **“A”** whose apex flows straight into a **play/record triangle**
sitting in the letter's counter, while the crossbar becomes an **editing timeline rail**
with keyframe nodes (cyan → magenta). Cutting + playback + timeline in one glyph.

## Specs

| Token | Value |
| --- | --- |
| Shape | Rounded square (Android Adaptive Icon compatible), corner radius = 22.5% |
| Background gradient | `#0A1020` → `#0F172A` → `#3B1665` → `#581C87` (midnight navy → deep violet) |
| Letterform gradient | `#5EEAD4` → `#38BDF8` → `#6366F1` → `#A855F7` → `#F0ABFC` |
| Accent cyan | `#22D3EE` / `#A5F3FC` |
| Accent magenta / pink | `#F472B6` / `#F0ABFC` |
| Play triangle | White → `#A5F3FC` → `#22D3EE` with cyan bloom |
| Clear space | Artwork stays inside the 66dp safe zone of the 108dp adaptive canvas |

## Files in the app

| Path | Purpose |
| --- | --- |
| `app/src/main/res/drawable/ic_launcher_background.xml` | Adaptive background (navy → violet gradient + cyan/violet blooms) |
| `app/src/main/res/drawable/ic_launcher_foreground.xml` | Adaptive foreground (A + play triangle + timeline rail) |
| `app/src/main/res/drawable/ic_launcher_monochrome.xml` | Android 13+ themed-icon layer |
| `app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml`, `ic_launcher_round.xml` | Adaptive icon definitions |
| `app/src/main/res/mipmap-{m,h,xh,xxh,xxxh}dpi/ic_launcher[_round].png` | Legacy launcher bitmaps (48/72/96/144/192 px) |
| `app/src/main/res/drawable/ic_app_logo.png` | In-app logo bitmap (512 px) |
| `index.html` (`.studio-logo`) | Web studio header mark, same gradients |

> Removed (UA-03/UA-04): `drawable/launch_screen.xml` (unreferenced legacy splash layer-list —
> the theme's `windowBackground` is `studio_dark_bg`, no SplashScreen API is used) and
> `drawable/ic_ah_studio_logo.jpg`, whose only reference was that unused splash file. The
> artwork survives in `app_icon_master.svg` / `app_icon_1024.png` here.

## Source artwork

- `app_icon_master.svg` — editable 1024×1024 master (rounded-square mask)
- `app_icon_1024.png` / `app_icon_round_1024.png` — store-listing exports

> Removed: the previous `drawable-nodpi/ic_launcher_fg_art.png` bitmap and the old
> scissor/play icon bitmaps in every `mipmap-*` bucket.
