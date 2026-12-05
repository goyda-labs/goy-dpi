# Goy DPI

Goy DPI объединяет два приложения для диагностики и настройки сетевых подключений. Android-приложение называется Zapret, Windows-виджет называется ZapretWidget.

| Платформа | Требования | Возможности |
|---|---|---|
| Android | Android 10 и новее | ByeDPI, Telegram-прокси, профили WARP и AmneziaWG, списки и диагностика |
| Windows | Windows x64, .NET Framework 4.8 | zapret1 и zapret2, автоподбор стратегий, обновление движков, списки Tachyon, Telegram-реле и WARP |

## Установка

Когда сборка доступна в [GitHub Releases](https://github.com/goyda-labs/goy-dpi/releases), выберите файл для своей платформы.

- **Android.** Откройте APK на телефоне. Android должен разрешать установку из выбранного источника. Приложение запрашивает системное разрешение VPN при включении соответствующего режима. APK с тестовой подписью предназначен для предварительной проверки. Установка поверх версии с другим сертификатом не поддерживается Android.
- **Windows.** Закройте предыдущий ZapretWidget через трей и запустите EXE. Для запуска сетевого движка виджет запрашивает повышение прав, необходимое WinDivert. В разделе «Ещё» можно выбрать движок и проверить для него обновления.

Стратегии zapret2 включают «Только TCP», «TCP + UDP» и «WireGuard». Автоподбор сравнивает первые две с контрольным замером без движка. WireGuard выбирается вручную. Списки Tachyon общие для обоих движков. Правила Direct исключают выбранные адреса из обработки, а Block применяет блокировку средствами Windows.

## Сборка из исходников

### Android

Используйте JDK 25, Android SDK 37 и Gradle Wrapper из каталога `android`. В отдельной локальной копии Android-проекта те же команды запускаются из её корня.

```powershell
cd android
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest
.\gradlew.bat :app:assembleRelease
```

Файлы находятся в `app/build/outputs/apk`. Release APK нужно подписать ключом выпуска перед распространением. Храните ключ отдельно от исходников.

### Windows

Нужны Windows PowerShell, .NET Framework 4.8, MSVC x64 Build Tools 2022 и распакованный пакет zapret1 от Flowseal. Скрипт загружает закреплённый Windows-комплект zapret2 и сверяет его SHA‑256. Если архив уже скачан, его путь можно передать параметром `-Zapret2Archive`.

```powershell
cd windows
powershell.exe -NoProfile -File .\build.ps1 -ZapretSource 'C:\path\to\zapret-discord-youtube'
```

Готовый EXE появится в `dist`. Архив драйвера для контроллера WARP ожидается в `dist/route-test/WarpSplitVm.zip`.

## Проверки и обратная связь

В отчёте об ошибке укажите версию приложения, ОС, выбранный движок и стратегию, а также первое сообщение об ошибке. Перед отправкой удалите из логов ключи VPN, секреты прокси и персональные данные.

## Сторонние компоненты

Платформы используют компоненты [zapret2](https://github.com/bol-van/zapret2), [zapret-discord-youtube](https://github.com/Flowseal/zapret-discord-youtube), [WinDivert](https://github.com/basil00/WinDivert), [Cygwin](https://cygwin.com/licensing.html), [ByeDPI](https://github.com/hufrea/byedpi) и другие зависимости. Тексты лицензий включённых Android-компонентов ByeDPI находятся в `android/app/src/main/assets/licenses/`.
