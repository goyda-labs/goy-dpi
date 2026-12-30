# GoyDPI для C# и .NET Framework x64

Добавьте ссылку на GoyDpi.Native.dll. Поместите её и goydpi_ffi.dll из
одного архива рядом с EXE приложения x64. Нужна сборка ядра с экспортом
goydpi_v1_reload. Проверка номера ABI сама по себе не гарантирует наличие
всех новых функций. Windows-клиент 1.x автоматически не переключается.

Пример для рабочего потока приложения с using GoyDpi.Native и using System.

```csharp
string profile = "version=1\nport=0\nplan=direct\n";
Result result = Core.Start(profile);
if (result != Result.Ok) throw new InvalidOperationException(result.ToString());
try
{
    Console.WriteLine("127.0.0.1:" + Core.Port);
    Stats stats;
    if (Core.GetStats(out stats) == Result.Ok)
        Console.WriteLine(stats.Active);
    // Здесь приложение использует сервер до завершения работы.
}
finally
{
    Result stopped = Core.Stop();
    if (stopped != Result.Ok) Console.Error.WriteLine(stopped);
}
```

Core управляет одним экземпляром на библиотеку. Вызывайте Stop только после
собственного успешного Start. Остановка ждёт завершения потоков и может
задержать интерфейс. Не вызывайте её в UI-потоке. Для проверки профиля
используйте Validate, для полной замены настроек новых сессий — Reload.
Передавайте строки без завершающего нуля. Лимит составляет 16384 байта UTF-8.

Core.PollEvent(out item) удаляет одно событие. Используйте одного читателя.
При Empty или Busy повторите опрос позже. Читайте выходные структуры только
при Result.Ok. При переполнении очереди из 256 событий появится пропуск
в Sequence. Version и Capabilities возвращают копии строк библиотеки.

Сборка из rust-core в PowerShell без NuGet:

```powershell
cargo build --release --locked
.\ffi\csharp\build.ps1
```

Скрипт собирает адаптер и тест с помощью Framework64 csc.exe, запускает
проверку на loopback и оставляет файлы в target/csharp-x64. Для поставки
нужны обе DLL. Smoke.exe нужен только для тестирования.
