# 🎬 ArProv - Professional Arabic CloudStream Extensions

<p align="center">
  <img src="https://img.shields.io/badge/Project-ArProv-blueviolet?style=for-the-badge&logo=android" alt="ArProv">
  <img src="https://img.shields.io/badge/Kotlin-Expert-7F52FF?style=for-the-badge&logo=kotlin" alt="Kotlin">
  <img src="https://img.shields.io/badge/Status-Optimized-green?style=for-the-badge" alt="Status">
</p>

<p align="center">
  <strong>The Gold Standard for Arabic Content on CloudStream. Clean, High-Performance, and Community-Driven.</strong>
</p>

<p align="center">
  <a href="README.md"><strong>العربية</strong></a> | <strong>English</strong>
</p>

## 📊 Statistics
- **Active Sites**: 21+ Providers
- **Extractors**: 15+ Extractors
- **Languages**: Arabic & English
- **Quality**: 4K, 1080p, 720p

---

## 🏗️ System Architecture

ArProv is designed with a modular architecture that separates content sourcing (Providers) from video link retrieval (Extractors). This ensures maximum stability and easy maintenance.

```mermaid
graph TD
    User([User App]) --> Core[CloudStream Core]
    Core --> Providers[ArProv Providers Library]
    
    subgraph "ArProv Logic"
        Providers --> CP[Cima4u Forum]
        Providers --> AS[ArabSeed]
        Providers --> AK[Akwam]
        
        CP --> tier[Tiered Poster Logic]
        CP --> ajax[AJAX Player Extraction]
    end
    
    ajax --> Ext[Common Extractors Box]
    Ext --> FM[FileMoon]
    Ext --> DM[DoodStream]
    Ext --> ST[StreamTape]
    
    FM --> CDN[(CDN / Video Hosts)]
    DM --> CDN
    ST --> CDN
    
    style ArProv Logic fill:#f9f,stroke:#333,stroke-width:2px
```

---

## 🚀 Key Features

*   🛡️ **Tiered Poster Extraction**: proprietary logic to ensure 100% catch rate for movie posters using local UI scoping and safe meta-tag fallbacks.
*   ⚡ **AJAX Player Retrieval**: Direct communication with server backends (`admin-ajax.php`) to bypass obfuscated frontend code.
*   🌍 **Universal Compatibility**: Optimized for Android, Android TV, and Web interfaces.
*   💎 **Premium Quality**: Support for multi-resolution streaming (4K, 1080p, 720p).

---

## 📦 Extension Directory

> [!IMPORTANT]
> **Status Check**: All providers listed below are fully functional and optimized, except for those specifically mentioned in the **Blocked / Not Working** section.

### ✅ Active & Optimized
| Provider | Genre | Package Name | Status Notes |
| :--- | :--- | :--- | :--- |
| **ArabSeed** | Movies & Series | `com.lagradost.cloudstream3.arabseed` | Working |
| **Akwam** | General Entertainment | `com.lagradost.cloudstream3.akwam` | Working |
| **FaselHD** | Arabic & International | `com.lagradost.cloudstream3.faselhd` | Working (CloudStream) / Needs FlareSolverr on Stremio |
| **Anime4up** | Anime & Movies | `com.lagradost.cloudstream3` | Working |
| **MovizLand** | Movies & Series | `com.lagradost.cloudstream3.movizlands` | Series works / Movies: `upbom.cam` empty player & `playmogo` CF 403 |
| **Cima4U** | Movies & Series | `com.lagradost.cloudstream3.cima4u` | Working (updated `/category/movies/`, `/series/`, `/anime/`) |
| **CimaClub** | Movies & Series | `com.lagradost.cloudstream3.cimaclub` | Working (MixDrop fixed via `unpackPacker`) |
| **QisatTv** | Series & Story | `com.lagradost.cloudstream3.qisat` | Working |
| **Fushaar** | Movies & Series | `com.lagradost.cloudstream3.fushaar` | Movies work / Series: `w.shadwo.pro` domain parked |
| **EgyBest** | Movies & Series | `com.lagradost.cloudstream3.egybest` | Working |
| **EgyDead** | Movies & Series | `com.lagradost.cloudstream3.egydead` | Working |
| **MyCima** | Movies & Series | `com.lagradost.cloudstream3.mycima` | Working |
| **Shahid4u** | Movies & Series | `com.lagradost.cloudstream3.shahid4u` | Working |
| **RistoAnime** | Dedicated Anime | `com.lagradost.cloudstream3.ristoanime` | Working |
| **Tuk Tuk Cinema** | Movies & Series | `com.lagradost.cloudstream3.tuk` | Working |
| **TopCinema** | Movies & Series | `com.lagradost.cloudstream3.topcinema` | Working |
| **iFilmTV (AR / EN / FA)** | Series, Movies & Live | `com.lagradost.cloudstream3.ifilmtv` | Working |
| **Shoffree** | Movies & Series | `com.lagradost.cloudstream3.shoffree` | Working (CloudStream) / Needs FlareSolverr on Stremio |
| **GogoAnime** | Anime (Sub/Dub) | `com.lagradost.cloudstream3.gogoanime` | Working (CloudStream) |

> [!NOTE]
> **Fushaar**: Some posters may be missing, and series episodes currently embed a parked domain (`w.shadwo.pro`). These are upstream website issues.
> **MovizLand**: Movies currently link only to `upbom.cam` (empty `<video>` tag) and `playmogo.com` (Cloudflare `403`).

### 🚫 Blocked / Discontinued / Under Maintenance
These providers are currently blocked, discontinued due to expired domains, or undergoing provider server maintenance.

| Provider | Reason | Status |
| :--- | :--- | :--- |
| **Alkawthar TV** | DNS failure / timeout (`alkawthartv.ir`) | `Unreachable` |
| **WitAnime** | API route changed (`POST /sources` returns `404`) | `Under Maintenance` |
| **GateAnime** | Domain expired / parked (`cdn-cgi/content`) | `Disabled` |
| **Cima4u Forum** | Forum website shut down with no current alternative | `Disabled` |
| **CimaNow** | Cloudflare Turnstile / public player servers disabled | `Under Maintenance` |
| **CimaLeek** | Turnstile protection and server system overhaul | `Under Maintenance` |
| **AnimeBlkom** | Cloudflare Block | `Disabled` |
| **FajerShow** | Cloudflare Block | `Disabled` |
| **ShahidMBC** | Geo-blocked / DRM | `Disabled` |
| **Animeiat** | Website Closed | `Disabled` |

---

## 🌐 Stremio Addon (`ArProv Stremio`)

A live **Stremio addon** port of ArProv is also available, hosted on Cloudflare Workers with 17 registered providers (39 catalogs) and a built-in provider configurator:

- **Configurator & One-Click Install:** [https://arabian.yamado.workers.dev/](https://arabian.yamado.workers.dev/)
- **Direct Manifest URL:** `https://arabian.yamado.workers.dev/manifest.json`
- **Current Version:** `v0.1.6`

---

## 🔧 Installation & Setup

> [!IMPORTANT]
> **Required Component**: You **MUST** install the **Extractors** extension from this repository. Most providers (like Fushaar, Akwam, etc.) rely on the common Extractors box to retrieve video links. Without it, you will see "No link found" errors.

### Instant Repositories
You can use the **shortcode** directly in CloudStream:
```text
arprov
```

Or copy and paste this URL into your CloudStream settings:

```text
https://raw.githubusercontent.com/ramailo1/arprov/main/repo.json
```

### Manual Build
```bash
./gradlew build
```

---

## 📝 Attribution & Legal

> [!NOTE]
> This project is a refined fork of [dhomred/cloudstream-extensions-arabic-v2](https://github.com/dhomred/cloudstream-extensions-arabic-v2).
> Re-architected and maintained by **ramailo1**.

## 🏆 Hall of Fame
We honor the brilliant minds who have contributed to the success of ArProv.

| Contributor | Achievement | Impact |
| :--- | :--- | :--- |
| **[Abodabodd](https://github.com/Abodabodd)** | **Anti-Scraping & Server Logic** | Unlocked `CimaNow` provider capabilities. |
| **[dhomred](https://github.com/dhomred)** | **Original Architect** | Foundation of the v2 extensions. |

Want to be here? Submit a fix or new provider!

Distributed under the **MIT License**. See [LICENSE](LICENSE) for more information.

---

<p align="center">
  ⭐ <strong>Support our work by starring this repository!</strong> ⭐
</p>
