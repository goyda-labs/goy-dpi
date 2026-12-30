# GoyDPI для Android и Android TV

AAR для API 28+ содержит Kotlin-адаптер, правила R8, разрешение INTERNET и
libgoydpi_ffi.so с libgoydpi_jni.so для arm64-v8a, armeabi-v7a, x86_64 и x86.
В Kotlin-приложении положите goydpi-core.aar в app/libs и добавьте
`implementation(files("libs/goydpi-core.aar"))` в dependencies модуля app.
Используйте Kotlin stdlib приложения. Не подключайте одновременно отдельные
копии этих библиотек через jniLibs.

Пример внутри рабочего потока сервиса с импортами org.goydpi.core.GoyDpi
и org.goydpi.core.Result.

```kotlin
val profile = "version=1\nport=0\nplan=direct\n"
check(GoyDpi.start(profile) == Result.OK)
try {
    val port = GoyDpi.port()
    // Здесь приложение использует локальный SOCKS5 на 127.0.0.1 и этом порту.
    val snapshot = GoyDpi.stats()
    if (snapshot.result == Result.OK) println(snapshot.value)
} finally {
    check(GoyDpi.stop() == Result.OK)
}
```

В одном процессе работает один сервер. Вызывайте stop только после успешного
собственного start. Вызовы синхронные, остановка ждёт освобождения ресурсов.
Для проверки профиля есть validate, для замены настроек новых сессий — reload.
При port=0 сохраняется текущий порт. Для другого порта нужен перезапуск.
Методы version, abiVersion, capabilities и status возвращают сведения о ядре.

Для pollEvent используйте одного читателя. При EMPTY или BUSY повторите
опрос позже. Нумерация sequence начинается с 1. Пропуски означают потерю
записей при переполнении очереди из 256 событий. В stats и pollEvent
значение value доступно только при OK.

Сборка на Linux x64 из rust-core требует rustup, JDK с JAVA_HOME, kotlinc с поддержкой Kotlin 2.2,
cc, zip, unzip и Android NDK с ANDROID_NDK_HOME. Запустите
`bash ffi/kotlin/build.sh`. Результат в target/kotlin/goydpi-core.aar.
Вариант с аргументом host проверяет только JNI на Linux JVM с -Xcheck:jni.
JVM-тест и кросс-сборка не подтверждают запуск на устройстве.
Приложение 1.x, маршрутизация через VpnService и интерфейс ТВ в этот
адаптер не входят.

В CI задача android-runtime извлекает classes.jar и библиотеки нужной
архитектуры из опубликованного AAR, собирает временный тестовый APK
и запускает Smoke.kt внутри Android через Instrumentation. Для телефона
используется API 35. Для ТВ скрипт выбирает из SDK доступный образ Android TV
или Google TV с API 28+, предпочитая x86_64, и проверяет наличие Leanback.
Эта проверка не охватывает сборку Gradle основного приложения, R8 или VPN.
