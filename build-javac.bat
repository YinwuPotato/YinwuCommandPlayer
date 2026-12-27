@echo off
setlocal enabledelayedexpansion
cd /d "%~dp0"

rem =====================================================================
rem  YinwuCommandPlayer builder  (Canvas 26.4.1 / Folia fork, Java 25)
rem
rem  用法：先指定服务器根目录，再运行本脚本
rem      set "YINWU_SERVER_ROOT=%USERPROFILE%\Minecraft"
rem      build-javac.bat
rem
rem  自动化时加 set "YINWU_NO_PAUSE=1" 可跳过结尾的 pause。
rem
rem  需要该目录下有：
rem      Van\libraries\io\canvasmc\canvas\canvas-api\canvas-api-*.jar  (API)
rem      Van\libraries\ 下全部 jar                                    (netty/guava/authlib 等)
rem      Van\versions\canvas-*.jar                                    (NMS)
rem =====================================================================

set "OUT_JAR=yinwu-commandplayer-0.8.12.jar"

if not defined YINWU_SERVER_ROOT (
  echo [ERR] 请先指定服务器根目录，例如：
  echo       set "YINWU_SERVER_ROOT=%USERPROFILE%\Minecraft"
  echo       该目录下应有 Van\libraries\ 与 Van\versions\
  goto fail
)
set "SERVER_ROOT=%YINWU_SERVER_ROOT%"

rem ---------- 1. 找 API jar 和服务端 jar ----------
set "API_JAR="
for /f "delims=" %%F in ('dir /b /s "%SERVER_ROOT%\Van\libraries\io\canvasmc\canvas\canvas-api\canvas-api-*.jar" 2^>nul') do (
  set "CAND=%%~fF"
  if not defined API_JAR set "API_JAR=!CAND!"
  if "!CAND!" GTR "!API_JAR!" set "API_JAR=!CAND!"
)
set "SERVER_JAR="
for /f "delims=" %%F in ('dir /b /s "%SERVER_ROOT%\Van\versions\canvas-*.jar" 2^>nul') do (
  set "CAND=%%~fF"
  if not defined SERVER_JAR set "SERVER_JAR=!CAND!"
  if "!CAND!" GTR "!SERVER_JAR!" set "SERVER_JAR=!CAND!"
)
if not defined API_JAR (
  echo [ERR] 找不到 canvas-api-*.jar，检查 YINWU_SERVER_ROOT
  goto fail
)
if not defined SERVER_JAR (
  echo [ERR] 找不到 Van\versions\canvas-*.jar，检查 YINWU_SERVER_ROOT
  goto fail
)

rem ---------- 2. javac（JDK 25；--release 21）----------
set "JAVAC="
if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" set "JAVAC=%JAVA_HOME%\bin\javac.exe"
if not defined JAVAC for /d %%D in ("%ProgramFiles%\Eclipse Adoptium\jdk-25*") do if not defined JAVAC if exist "%%~fD\bin\javac.exe" set "JAVAC=%%~fD\bin\javac.exe"
if not defined JAVAC if exist "%ProgramFiles%\Java\jdk-25\bin\javac.exe" set "JAVAC=%ProgramFiles%\Java\jdk-25\bin\javac.exe"
if not defined JAVAC where javac.exe >nul 2>nul && set "JAVAC=javac.exe"
if not defined JAVAC (
  echo [ERR] 找不到 javac.exe，请装 JDK 25 或设置 JAVA_HOME
  goto fail
)
set "JAR=jar.exe"
if /i not "%JAVAC%"=="javac.exe" for %%D in ("%JAVAC%") do set "JAR=%%~dpDjar.exe"

echo API    : %API_JAR%
echo Server : %SERVER_JAR%
echo javac  : %JAVAC%
"%JAVAC%" -version
echo.

rem ---------- 3. 编译（classpath 太长，交给 PowerShell 写 @argfile）----------
if exist out rmdir /s /q out
if exist target rmdir /s /q target
mkdir out
mkdir target
set "LIBDIR=%SERVER_ROOT%\Van\libraries"
set "OUTDIR=%CD%\out"
set "SRCDIR=%CD%\src\main\java"
set "ARGFILE=%CD%\target\javac-args.txt"
powershell -NoProfile -ExecutionPolicy Bypass -Command "$jars=Get-ChildItem -LiteralPath $env:LIBDIR -Recurse -Filter *.jar | ForEach-Object { $_.FullName }; $cp=((@($env:API_JAR,$env:SERVER_JAR) + $jars) -join ';') -replace '\\','/'; $d=$env:OUTDIR -replace '\\','/'; $srcs=Get-ChildItem -LiteralPath $env:SRCDIR -Recurse -Filter *.java | ForEach-Object { $_.FullName -replace '\\','/' }; $d=([char]34).ToString()+$d+[char]34; $cp=([char]34).ToString()+$cp+[char]34; $srcs=@($srcs | ForEach-Object { ([char]34).ToString()+$_+[char]34 }); $l=@('-encoding','UTF-8','--release','21','-proc:none','-d',$d,'-cp',$cp) + $srcs; [System.IO.File]::WriteAllLines($env:ARGFILE,$l,(New-Object System.Text.UTF8Encoding($false)))"
if errorlevel 1 goto fail
echo [1/2] compiling ...（API + 服务端 jar + %SERVER_ROOT% 下全部库）
"%JAVAC%" "@%ARGFILE%"
if errorlevel 1 goto fail

rem ---------- 4. 打包 ----------
echo [2/2] packaging ...
if not exist "out\META-INF" mkdir "out\META-INF"
copy /y "LICENSE" "out\META-INF\LICENSE" >nul || goto fail
copy /y "THIRD-PARTY.md" "out\META-INF\THIRD-PARTY.md" >nul || goto fail
"%JAR%" --create --file "%OUT_JAR%" -C out . -C src\main\resources .
if errorlevel 1 goto fail

echo.
echo [OK] %CD%\%OUT_JAR%
echo      复制到 %SERVER_ROOT%\Van\plugins\ 然后重启 Van。
if not defined YINWU_NO_PAUSE pause
exit /b 0

:fail
echo.
echo [ERR] 构建失败。
echo       若报 "class file has wrong version 69.0"，说明 javac 太旧，必须用 JDK 25。
if not defined YINWU_NO_PAUSE pause
exit /b 1
