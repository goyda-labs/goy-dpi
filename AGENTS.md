# GoyDPI — передача работы между сессиями

Рабочая ветка ядра — v2-rust. Основная разработка в rust-core/. Сначала проверь git status -sb, git log -5 --oneline, rust-core/README.md и актуальность ветки относительно origin. При чистой рабочей копии v2-rust синхронизируй её через git pull --ff-only origin v2-rust. При расхождении сохрани локальные правки и сообщи о конфликте.

Цель — общее ядро Rust для Linux, macOS, Windows, Android и Android TV. Сохраняй работоспособность клиентов 1.x. Не меняй main без отдельного запроса.

## Настройка CI по просьбе пользователя

Пока не запускать сборки macOS в GitHub Actions из-за очередей. Проверять macOS локально из rust-core/ командами bash test-macos.command и bash package-macos.sh. В core.yml по умолчанию только Windows и Ubuntu. Ручной параметр include_macos оставлять выключенным до отдельной просьбы пользователя. Не перезапускать старые workflow с macOS.

## Этап 1 после a0554bf — пакетная обработка и автовыбор

- Приоритет пользователя — нативный Rust и автовыбор, эталон Windows. Встроенные списки отложены. Ориентиры: github.com/bol-van/zapret и zapret2, hufrea/byedpi, ValdikSS/GoodbyeDPI, reqrypt.org/windivert-doc.html. Код свой.
- serve ... auto выбирает на следующем соединении по заголовкам TLS/443. packet и auto-packet экспериментальны, только Windows x64 с установленным WinDivert 2.2. Условия и ограничения в rust-core/README.md. Библиотека Rust остаётся forbid(unsafe_code), FFI изолирован в src/divert.rs у CLI.
- 5f5d934: по 16 проверок feedback в Windows и Ubuntu (52363499468), локально macOS Universal и 21 тест Rust. Добавлена явная команда packet-check для Windows x64 с драйвером, проверяет отправку двух сегментов и 128 байт на loopback. Она не устанавливает WinDivert и не запускается в обычном CI. На физической Windows ещё не проверена.
- Проверены синтетическая сегментация, переходы селектора, loopback с имитацией обработчика, Windows cargo check с macOS. Нужны проверка WinDivert на Windows и сравнение direct/packet/auto-packet на своей сети. Не считать успех CI доказательством работы драйвера или доступности сайта.

## Пользовательские списки a0554bf

- Эталон поведения — Windows 1.x, в первую очередь windows/src/Lists.cs и Core.cs. Не считать Rust заменой winws. Клиенты 1.x не изменены.
- Добавлен необязательный --lists DIR перед check, route и serve. Читает три пользовательских файла Windows (см. rust-core/README.md). Приоритет у блокировок rules.txt, затем исключения доменов и IP/CIDR, затем выбор split по домену. Без флага всё как раньше. route с четвёртым аргументом PLAN показывает решение до DNS.
- macOS arm64: 17 тестов Rust, строгий Clippy, release и Universal прошли, 15 локальных проверок включая windows_lists. В артефакты Windows и Ubuntu добавлены Python-диагностика и тесты.
- Встроенные list-general.txt и list-google.txt не включать без явного выбора.

## Предыдущая проверка 8828d1f

- 0.3.0-alpha.1. SOCKS5 TCP CONNECT, фильтры, числовой split, Python-каталог и диагностика. Совместимость со сторонними движками не подтверждена.
- GitHub Actions https://github.com/goyda-labs/goy-dpi/actions/runs/52361496956 на 8828d1f полностью прошёл на Ubuntu, Windows и macOS. В каждом feedback и отчёте Universal 14/14 локальных проверок, внешняя проверка отключена. Ранее 52357904076 не получил macOS runner за 15 минут.
- Упаковка через package-macos.sh общая с CI, lipo проверяет архитектуры отдельно. Проверены подпись ad hoc обеих архитектур архива из CI и 14 тестов извлечённого x86_64 через Rosetta. Нотарификации нет.
- Windows: перед отказом дочитываем известный формат SOCKS5 до порта. При параллельных передачах иногда зависало чтение эхо-ответа, увеличение таймаута не помогло. С 8828d1f потоки используют общие TcpStream через thread::scope без try_clone. Windows прошла по три прогона direct и split в каждом из двух запусков. Причина таймаута окончательно не доказана. При повторении см. timeout_smoke_lines в core-windows-latest/feedback.json.
- Локально macOS 27.0.1 arm64, Rust/Cargo 1.99.1, Python 3.14.8, Command Line Tools. Прошли release offline, 15 тестов Rust, 10 Python, строгий Clippy и по пять дополнительных запусков direct и split. Из rust-core/ запускать bash test-macos.command и bash package-macos.sh.
- В начале сессии feedback.py --online прошёл. Затем GitHub исчерпал анонимную квоту (github_api_quota_403). Теперь sync прекращает запросы после первого такого отказа и сохраняет действующий каталог. Проверено на реальном отказе и в тесте.
- Следующий шаг на Ubuntu из rust-core/: cargo build --release --offline, cargo test --offline и python3 feedback.py --online после обновления квоты. Следить за повторяемостью Windows CI.

## Завершение работы

При смене машины обновляй раздел состояния: что изменилось, что реально проверено, открытые проблемы и следующий шаг. Сверяйся с последними коммитами. Включай сводку в коммит с изменениями. Проверяй, что разрешённые к публикации коммиты дошли до origin/v2-rust. Не публикуй переписку, персональные сведения, ключи, частные конфигурации и локальные отчёты.
