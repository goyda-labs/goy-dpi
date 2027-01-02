# GoyDPI Core и открытые семейства стратегий

Срез для Rust-ядра d701051 на 29 декабря 2026 года. Сравнение основано на исходниках GoyDPI и публичной документации проектов. Профили сторонних авторов здесь не запускались. Репозитории меняются, некоторые подборки существуют только в обсуждениях и пользовательских файлах. Полного реестра нет.

**Покрытие частичное.** Один алгоритм с разными параметрами может дать сотни профилей. Профиль может сочетать несколько алгоритмов, правила отбора трафика и условия перехода к следующему варианту. В [zapret2](https://github.com/bol-van/zapret2) автор может добавить новый алгоритм на Lua. Процент от «всех возможных стратегий» поэтому не определён.

## Что поддерживает Rust-ядро

| Семейство | Статус | Граница реализации |
|---|---|---|
| Выбор резервного адреса TCP | Есть | `auto-connect` запоминает доступный после ошибки подключения адрес на 60 секунд и перепроверяет его по актуальному ответу DNS. `auto-dual` начинает вторую попытку по другому семейству IP через 250 мс или сразу при ошибке первого адреса. Успех TCP не подтверждает TLS. |
| Обычное проксирование | Есть | SOCKS5 TCP CONNECT и UDP ASSOCIATE, IPv4 и IPv6 при наличии стека. |
| Разделение потока в заданных местах | Есть | `split:N,N`, до 16 позиций в первых 16 КиБ. Отдельные записи в сокет не гарантируют отдельных TCP-сегментов на линии. |
| Выбор позиции по TLS | Есть | `split:tls`, `split:sni`, `split:mid-sni`, `split:mid-sld`, `split:1,mid-sld`, `split:sni,mid-sni`. Перед sni, mid-sni и mid-sld допустимо до 15 возрастающих числовых границ. Разбор ClientHello может охватывать несколько чтений и TLS-записей. |
| Изменение границ TLS-записей | Частично | `tlsrec:1+s` и `tlsrec:3+s` делят один открытый ClientHello на две записи. Доступны в auto и auto-packet. Для tlsrec поддержано до 15 возрастающих смещений N+s либо убывающих расстояний end-N внутри имени. В автовыборе есть `tlsrec:1+s,3+s` и `tlsrec:end-3,end-1`. Для имени с точкой автовыбор также пробует границы перед первой точкой и после неё через `tlsrec:first-dot` и `tlsrec:first-label`. В автовыбор также входят середины первой и последней метки `tlsrec:mid-first-label` и `tlsrec:mid-last-label`. Для предпоследней метки длиной от трёх байтов со смещением от 3 автовыбор добавляет `tlsrec:sld-head` и `tlsrec:sld-tail`. В автовыборе `tlsrec:first-tail` делит первую метку перед последним байтом, `tlsrec:last-head` делит последнюю после первого байта. В режиме auto для имени с точкой доступны границы перед самим именем `tlsrec:sni-start`, перед его длиной `tlsrec:sni-length`, перед типом имени `tlsrec:sni-type` и перед длиной списка `tlsrec:sni-list`. Для заголовка расширения server_name добавлены автоматические позиции перед длиной `tlsrec:extension-length` и типом `tlsrec:extension-start`. Позиции `tlsrec:suites` и `tlsrec:extensions` перед длинами списков наборов шифров и расширений также доступны в auto. В авто доступны `tlsrec:session-id` и `tlsrec:compression` перед длинами идентификатора сессии и списка методов сжатия. Автовыбор также поддерживает `tlsrec:hello-body` и `tlsrec:random` перед телом ClientHello и полем random. В автовыбор входят tlsrec:body-sni и tlsrec:body-mid-sni с тремя записями TLS и границами после заголовка рукопожатия и перед SNI или в середине имени. В tlsrec:body-sni-length и tlsrec:body-extension-start автовыбор также проверяет вторую границу перед длиной имени и перед расширением SNI. В tlsrec:body-sni-list и tlsrec:body-extension-length вторая граница проходит перед длиной списка имён или длиной данных расширения. В автовыбор также входят tlsrec:body-sni-type и tlsrec:body-extensions с границей перед типом имени или общей длиной расширений. В tlsrec:body-suites и tlsrec:body-compression вторая граница стоит перед длиной списка наборов шифров или методов сжатия. Вручную также доступны середины имени и предпоследней метки в `tlsrec:mid-sni` и `tlsrec:mid-sld`. Отсчёт от конца имени задаёт `tlsrec:end-N`, границы перед последней точкой и после неё задают `tlsrec:last-dot` и `tlsrec:last-label`. См. [zapret](https://github.com/bol-van/zapret) и [ByeDPI](https://github.com/hufrea/byedpi). |
| Пакетное разделение и изменение порядка | Частично | `packet` и `packet-sni` через WinDivert на Windows x64. Поддержан также disorder:1 и переход по torst, reset или timeout на tlsrec:N+s. Только первый IPv4/TCP-сегмент проксируемого потока, две части и две позиции. Внутри одного сегмента packet-sni учитывает несколько записей TLS. Системного перехвата всех приложений нет. |
| Обработка серий UDP | Эксперимент | `auto-udp` объединяет выбор QUIC с неблокирующим чтением коротких серий из одного сокета. Выигрыш по задержке не подтверждён. |
| Перестановка UDP/QUIC | Эксперимент | `--quic-pair` обрабатывает первую подходящую пару соседних Initial v1/v2 с совпадающими идентификаторами. `auto-quic` выбирает перестановку только для уже доступной пары, без ожидания. Пока нет обучения по ответам UDP, анализа внутреннего имени или изменения содержимого. |
| Изменение HTTP-заголовков и формата запроса | Частично | Первый GET или HEAD HTTP/1.1, режимы `http:lower-host`, `http:split-host`, `http:split-method`, `http:host-order` (порядок полей), `http:host-space` (перенос отступа), `http:target-escape-case` (регистр шестнадцатеричных цифр URI), `http:pace-head` (пауза между строкой запроса и заголовками), `http:explicit-accept` (добавление Accept при его отсутствии), `http:escape-path` (кодирование первого символа пути), `http:absolute-target` (абсолютная форма URI). На TCP/80 после сброса до ответа следующий запрос на новом соединении пробует очередной план. Отдельное семейство в [GoodbyeDPI](https://github.com/ValdikSS/GoodbyeDPI) и [ByeDPI](https://github.com/hufrea/byedpi). |
| Дополнительные пакеты, дублирование, перекрывающиеся диапазоны TCP, параметры TCP/IP | Нет | В [zapret](https://github.com/bol-van/zapret) это отдельные механизмы. Изменение порядка двух исходных частей не покрывает их. |
| IP-фрагментация, особые режимы IPv6, обработка установки TCP-соединения | Нет | Обычная передача IPv6 и прикладное разделение потока не дают этих функций. См. [zapret](https://github.com/bol-van/zapret). |
| Управление DNS и отдельные правила для ответов | Частично | Системное разрешение имён и фильтрация адресов. В `auto-dns` и `auto-hybrid` до восьми заголовков SOCKS на UDP-ассоциацию. После двух совпадающих разрешений адрес используется до конца исходного окна в одну секунду. Нет собственного DNS-прокси с перенаправлением запросов или фильтра подставных ответов. См. [GoodbyeDPI](https://github.com/ValdikSS/GoodbyeDPI). |
| Выбор по доменам, адресам и исключениям | Частично | Правила и пользовательские списки. Нет полной совместимости с произвольными составными профилями сторонних движков. |
| Автовыбор | Частично | `auto` и `auto-packet` учитывают начало TLS-обмена на TCP/443. Решение действует при следующем подключении для имени и семейства IP. Режимы не оценивают все внешние профили и не ранжируют их по скорости. |
| Программируемые цепочки, импорт готовых наборов | Частично | План auto-chain поддерживает до четырёх условных резервов TLS с запоминанием всей успешной ступени. В одной ступени до 15 позиций от начала либо конца SNI, например `auto-chain:reset=1+s/3+s,timeout=end-3/end-1`. Через --chain исполняются правила --filter-tcp с --new по первому совпадению. Строгий импорт поддерживает числовые позиции и изолированные multisplit с завершающим midsld и числовыми границами перед ним. [Разбор 21 команды](../rust-core/README.md#результаты-импорта-21-команды). Интерпретатора Lua, BAT или shell нет. |

Проверка по коду — [CLI](../rust-core/src/main.rs), [автовыбор](../rust-core/src/auto.rs), [TCP](../rust-core/src/tcp.rs), [план разделения](../rust-core/src/split.rs), [обработка пакетов](../rust-core/src/packet.rs), [QUIC](../rust-core/src/quic.rs) и [каталог](../rust-core/catalog.py).

## Где хранятся профили и описания

| Источник | Где смотреть | Что там находится |
|---|---|---|
| [bol-van/zapret](https://github.com/bol-van/zapret) | README, `blockcheck.sh`, `nfq`, `tpws` | Исходный движок, описание семейств и проверок. |
| [bol-van/zapret2](https://github.com/bol-van/zapret2) | `lua`, `blockcheck2.d`, `blockcheck2.sh`, [руководство](https://github.com/bol-van/zapret2/blob/master/docs/manual.md) | Библиотека функций, сценарии и средства проверки второго поколения. |
| [hufrea/byedpi](https://github.com/hufrea/byedpi) | README, `desync.c`, `packets.c`, `proxy.c` | Реализация прокси и документация параметров, в том числе автоматического режима. |
| [ValdikSS/GoodbyeDPI](https://github.com/ValdikSS/GoodbyeDPI) | README, `src` | Режимы Windows и код пакетной обработки. |
| [Flowseal/zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube) | `general*.bat`, `lua` | Наборы для Windows. Состав зависит от версии сборки. |
| [zapret-discordyoutube/zapret2-youtube-discord](https://github.com/zapret-discordyoutube/zapret2-youtube-discord) | `presets`, `lua` | Готовые профили zapret2 для Windows. |
| [Dunterbabochka/zapret2-next](https://github.com/Dunterbabochka/zapret2-next) | `presets`, `strategies` | Ещё одна коллекция для Windows. Возможны пересечения с другими сборками. |
| [CherretGit/zaprett-repo](https://github.com/CherretGit/zaprett-repo) | [strategies.json](https://github.com/CherretGit/zaprett-repo/blob/main/strategies.json), `index.json` | Машиночитаемый каталог. Доменные списки и наборы IP хранятся отдельно. |
| [Sergeydigl3/zapret-discord-youtube-linux](https://github.com/Sergeydigl3/zapret-discord-youtube-linux) | `custom-strategies`, README | Порт на Linux, пользовательские профили и привязка к версии источника. |
| [zapret-discordyoutube/magisk-zapret2](https://github.com/zapret-discordyoutube/magisk-zapret2) | README и [описание формата](https://github.com/zapret-discordyoutube/magisk-zapret2/blob/main/docs/PRESET_PROFILE_STRATEGY_CONTRACT_RU.md) | Профили Android с системными привилегиями. |
| [romanvht/ByeDPIManager](https://github.com/romanvht/ByeDPIManager) | README, пользовательский `cmds.txt` | Менеджер и тестирование наборов ByeDPI. |
| [konst-sol/testbyedpi.sh](https://github.com/konst-sol/testbyedpi.sh) | README, тестовый скрипт | Проверка переданного пользователем списка. Это инструмент, а не исчерпывающий каталог. |

## Другие реализации для сравнения

- [dpibreak](https://github.com/dilluti0n/dpibreak) — реализация на Rust для Linux и Windows. [SpoofDPI](https://github.com/xvzc/SpoofDPI) — проект на Go.
- [PowerTunnel](https://github.com/krlvm/PowerTunnel) и его [LibertyTunnel](https://github.com/krlvm/LibertyTunnel) разделяют прокси и модуль обработки.
- [ByeDPIAndroid](https://github.com/dovecoteescapee/ByeDPIAndroid), [ByeByeDPI](https://github.com/romanvht/ByeByeDPI) и [zaprett](https://github.com/CherretGit/zaprett) показывают разные варианты интеграции с Android. [Пакеты OpenWrt](https://github.com/remittor/zapret-openwrt) относятся к развёртыванию на маршрутизаторах.

Встроенный каталог GoyDPI знает только четыре источника — zapret, zapret2, ByeDPI и Flowseal. При синхронизации он читает отдельные файлы по маске. Поддержка ссылки на репозиторий не означает совместимость со всеми профилями. Внешние сценарии не исполнялись и не включались в поставку.

## Проверка локальных файлов

Начиная с обновления после 5134fda, в rust-core доступна команда
`python3 catalog.py audit examples.txt`. Она проверяет фрагменты тем же
разборщиком, что и импорт, без изменения активного каталога. В тестовом
файле семь принятых фрагментов дают четыре уникальных плана. Два фрагмента
отклонены. Этот результат относится только к тестовому файлу.
