@rem ============================================================
@rem HybridFileXfer C# build (Windows, zero extra software needed)
@rem Uses the in-box csc.exe; output targets .NET Framework 4.8
@rem (preinstalled on Win10/11, no runtime install required).
@rem ============================================================
@echo off
setlocal
cd /d "%~dp0.."

set CSC=%WINDIR%\Microsoft.NET\Framework64\v4.0.30319\csc.exe
if not exist "%CSC%" set CSC=%WINDIR%\Microsoft.NET\Framework\v4.0.30319\csc.exe
if not exist "%CSC%" (
    echo [ERROR] csc.exe not found: .NET Framework 4.x is required.
    exit /b 1
)

set OUT=HybridFileXfer.exe
if exist "%OUT%" del "%OUT%"

"%CSC%" /nologo /target:exe /platform:anycpu /optimize+ /codepage:65001 /warn:3 /out:"%OUT%" ^
  /r:System.dll /r:System.Core.dll /r:System.Windows.Forms.dll /r:System.Drawing.dll ^
  src\DataByteChannel.cs ^
  src\Identifiers.cs ^
  src\Beans.cs ^
  src\FxDirectory.cs ^
  src\HfxUtils.cs ^
  src\Strings.cs ^
  src\BlockingQueues.cs ^
  src\FileBlock.cs ^
  src\NativeMemory.cs ^
  src\Callbacks.cs ^
  src\TransferConnection.cs ^
  src\SpeedMonitor.cs ^
  src\ReadFileCall.cs ^
  src\WriteFileCall.cs ^
  src\SendFileCall.cs ^
  src\ReceiveFileCall.cs ^
  src\HfxService.cs ^
  src\HfxClient.cs ^
  src\HfxServer.cs ^
  src\DiscoveryClient.cs ^
  src\DiscoveryServer.cs ^
  src\ClipboardIO.cs ^
  src\ClipSyncClient.cs ^
  src\Main.cs

if errorlevel 1 (
    echo [ERROR] build failed.
    exit /b 1
)
echo [OK] build done: %CD%\%OUT%
endlocal
