# Swift и GoyDPI

Адаптер импортирует общий заголовок через CGoyDpi. Для локальной проверки
на Mac с Xcode Command Line Tools выполните из rust-core:

```sh
cargo build --release --locked
bash ffi/swift/test.sh
```

Скрипт собирает GoyDpiKit, связывает тест с нативной библиотекой текущей
архитектуры и запускает проверку. На Linux используется .so, на Mac — .dylib.
Для подключения исходника к Xcode добавьте GoyDpi.swift в свой target,
в Swift Import Paths укажите каталог ffi/swift с module.modulemap,
в Library Search Paths — каталог сборки с libgoydpi_ffi.dylib.
Сохраните относительный путь к ffi/include/goydpi.h. При поставке приложения
отдельно проверьте встраивание библиотеки, её install name, rpath и подпись.

Пример для рабочего потока при сборке отдельного модуля:

```swift
import GoyDpiKit

func withServer(_ use: (UInt16) throws -> Void) throws {
    let profile = "version=1\nport=0\nplan=direct\n"
    try GoyDpi.start(profile)
    do {
        try use(GoyDpi.port())
    } catch {
        try? GoyDpi.stop()
        throw error
    }
    try GoyDpi.stop()
}
```

У библиотеки один сервер. Вызывайте stop только после успешного start,
вне главного потока. Для проверки и горячей замены профиля есть validate
и reload. Методы stats и pollEvent возвращают копии данных. nil означает
пустую очередь, Failure.native(12) — повторите опрос позже. Числовые коды
ошибок и событий описаны в [контракте C ABI](../README.md).
