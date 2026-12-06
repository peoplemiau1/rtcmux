<div align="center">

# RTCMUX

**Многопоточный зашифрованный туннель (TCP + UDP, IPv4 / IPv6) поверх WebSocket-мостов видеоконференций Kontur.Talk с нативным Android VPN-клиентом.**

[![AI Assisted](https://img.shields.io/badge/AI-Assisted-6E56CF?style=for-the-badge)](https://github.com/mefengl/made-by-ai)
[![Rust](https://img.shields.io/badge/Rust-000000?style=for-the-badge&logo=rust&logoColor=white)](https://www.rust-lang.org/)
[![Android](https://img.shields.io/badge/Android-3DDC84?style=for-the-badge&logo=android&logoColor=white)](https://developer.android.com/)
[![Java](https://img.shields.io/badge/Java-11+-ED8B00?style=for-the-badge&logo=openjdk&logoColor=white)](https://openjdk.org/)
[![ChaCha20-Poly1305](https://img.shields.io/badge/AEAD-ChaCha20--Poly1305-0F172A?style=for-the-badge)](https://datatracker.ietf.org/doc/html/rfc8439)
[![Dual-Stack](https://img.shields.io/badge/Dual--Stack-IPv4%20%2F%20IPv6-1D4ED8?style=for-the-badge)](https://datatracker.ietf.org/doc/html/rfc8200)
[![Multi-User](https://img.shields.io/badge/Server-Multi--User-059669?style=for-the-badge)](#multi-user)
[![Release](https://img.shields.io/github/v/release/peoplemiau1/rtcmux?style=for-the-badge&color=111827)](https://github.com/peoplemiau1/rtcmux/releases/latest)

</div>

---

## Обзор

`rtcmux` агрегирует до **8 параллельных unicast-линий** (`colibri-ws`) внутри одной комнаты Kontur.Talk в единый зашифрованный мультиплексированный туннель с поддержкой **TCP**, **UDP**, **IPv4/IPv6** и автоматическим восстановлением пакетов при ротации соединений.

### Ключевые возможности

| Компонент | Реализация |
|---|---|
| Транспорт | До 8 параллельных `colibri-ws` линий с разнесённой ротацией (120 с, graceful drain 250 мс) |
| Шифрование | `ChaCha20-Poly1305` AEAD + вывод направленных ключей `BLAKE3` + окно anti-replay на 16384 пакета |
| Мультиплексор | `StreamMux` с SACK/ARQ, приоритетной очередью ACK/DNS/SYN и контролем перегрузки (anti-bufferbloat) |
| Отказоустойчивость | Опциональный адаптивный `Reed-Solomon FEC` для ненадёжных UDP-транспортов |
| Сервер | Multi-user хаб на одной комнате: изоляция сессий по `salt` и/или раздельным PSK, строгий unicast |
| Android-клиент | Нативный APK (`minSdk 28`, 1.4 МБ) с `hev-socks5-tunnel`, выбором 2/4/6/8 линий, переключателем QUIC и встроенными корнями GlobalSign R46/E46/R3/R6 |
| Телеметрия | Встроенный HTTP `/stats` JSON с метриками по каждому подключённому устройству |

---

## Архитектура

```text
+----------------------------------+          +-----------------------------------+
|      Android / CLI Client        |          |           RTCMUX Server           |
|                                  |          |                                   |
|  Apps -> VPN (hev-socks5-tunnel) |          |  KtalkMultiHub (8 staggered lanes)|
|       -> Local SOCKS5 (TCP/UDP)  |          |       -> O(1) salt router         |
|       -> StreamMux + AEAD        |  TLS WS  |       -> Per-client SessionCrypto |
|       -> 2..8 KtalkLeg lanes  <===============>     -> Per-client Multipath/Mux |
+----------------------------------+  ktalk   |       -> Dual-Stack TCP/UDP Egress|
                                              +-----------------------------------+
```

---

## Требования для сборки

| Цель | Необходимые инструменты |
|---|---|
| Сервер / CLI | Rust `1.80+` (`cargo`, `rustc`) |
| Android APK | JDK `11+` (`javac`, `keytool`), Android SDK (`build-tools;34.0.0`, `platforms;android-34`), `zip` |

---

## Сборка

В корне репозитория находится единый скрипт сборки [build.sh](build.sh) и отдельный скрипт сборки APK [android/build.sh](android/build.sh).

### Всё сразу (тесты + сервер + Android APK)

```bash
./build.sh all
```

### Отдельные цели

```bash
./build.sh test
./build.sh server
./build.sh android
./build.sh install
./build.sh clean
```

Артефакты после сборки:
- Сервер / CLI: `target/release/rtcmux`
- Подписанный Android APK: `android/rtcmux-android.apk`

Переменные окружения для подписи APK:

| Переменная | По умолчанию | Описание |
|---|---|---|
| `ANDROID_SDK_ROOT` | `/opt/android-sdk` | Путь к Android SDK |
| `RTCMUX_KEYSTORE` | `android/rtcmux-release.jks` | Путь к JKS-хранилищу ключей |
| `RTCMUX_KEY_ALIAS` | `rtcmux` | Алиас ключа |
| `RTCMUX_KEY_PASS` | `rtcmux123` | Пароль хранилища и ключа |

---

## Быстрый старт

### 1. Генерация конфига сервера и клиентской ссылки

```bash
rtcmux genlink \
  --room "https://tenant.ktalk.ru/your-room" \
  --name ktalk \
  --server-out /etc/rtcmux/server.yaml
```

Команда создаст `/etc/rtcmux/server.yaml` со случайным 32-байтным PSK и выведет ссылку вида:

```text
rtcmux://<64-hex-psk>@ktalk?room=https%3A%2F%2Ftenant.ktalk.ru%2Fyour-room&fec=0#ktalk
```

### 2. Запуск сервера

```bash
rtcmux run -c /etc/rtcmux/server.yaml
```

Число серверных линий можно задать переменной `RTCMUX_LANES` (по умолчанию `8`, диапазон `2..12`).

### 3. Подключение CLI-клиента (SOCKS5)

```bash
rtcmux run --link "rtcmux://<psk>@ktalk?room=https%3A%2F%2Ftenant.ktalk.ru%2Fyour-room&fec=0#ktalk" --socks5 127.0.0.1:1080
```

### 4. Подключение Android-клиента

1. Установите `android/rtcmux-android.apk` на устройство (`Android 9+`).
2. Скопируйте ссылку `rtcmux://...` и импортируйте её в приложении.
3. Выберите число линий (`2 / 4 / 6 / 8`), при необходимости включите `QUIC`, нажмите кнопку запуска.

---

## Multi-User

Сервер в режиме Kontur.Talk автоматически работает как **multi-user хаб** на одной комнате:

- Несколько устройств могут подключаться одновременно **по одной и той же ссылке** — каждое устройство получает изолированную сессию по своему случайному `salt`, отдельный `StreamMux`, отдельный контроль перегрузки и строго unicast-маршрутизацию.
- При необходимости можно выдать каждому пользователю отдельный отзывной ключ в `/etc/rtcmux/server.yaml`:

```yaml
role: server
psk: "0000000000000000000000000000000000000000000000000000000000000000"
users:
  - name: alice
    psk: "1111111111111111111111111111111111111111111111111111111111111111"
  - name: bob
    psk: "2222222222222222222222222222222222222222222222222222222222222222"
fec:
  enabled: false
stats_listen: "127.0.0.1:25496"
legs:
  - type: ktalk
    name: ktalk-1
    room_url: "https://tenant.ktalk.ru/your-room"
    display_name: "Host"
    max_bitrate_bps: 80000000
```

Получить персональную ссылку для пользователя:

```bash
rtcmux share -c /etc/rtcmux/server.yaml --user alice
```

---

## Мониторинг (`/stats`)

```bash
curl -s http://127.0.0.1:25496/stats
```

Возвращает состояние всех 8 линий комнаты и список активных клиентских сессий (`connected_clients`, `session_id`, `user`, `salt`, `active_lanes`, `rtt_ms`, `active_streams`, `tx_bytes`, `rx_bytes`, `retransmits`).

---

## Структура проекта

```text
rtcmux/
├── build.sh                  
├── Cargo.toml
├── examples/
│   ├── server.yaml
│   └── client.yaml
├── src/
│   ├── main.rs
│   ├── lib.rs
│   ├── config.rs
│   ├── crypto.rs
│   ├── wire.rs
│   ├── fec.rs
│   ├── multipath.rs
│   ├── mux.rs
│   ├── egress.rs
│   ├── socks5.rs
│   ├── server.rs
│   └── carrier/
│       ├── mod.rs
│       ├── ktalk.rs
│       └── udp.rs
├── tests/
│   ├── multipath_failover.rs
│   └── multi_user.rs
├── clients/
│   └── termux_client.py
└── android/
    ├── build.sh
    ├── AndroidManifest.xml
    ├── res/
    ├── libs/
    └── src/ru/rtcmux/app/
```
