@echo off
setlocal
pushd "%~dp0.." || exit /b 1
set "runId=%~1"
if not defined runId set "runId=model-check"
if defined RESULTS_BACKEND if /i not "%RESULTS_BACKEND%"=="local" (
    echo This check uses DynamoDB Local.
    exit /b 1
)
set "maven=mvn.cmd"
where mvn.cmd >nul 2>nul
if errorlevel 1 (
    for /d %%I in ("%ProgramFiles%\JetBrains\IntelliJ IDEA*") do (
        if exist "%%I\plugins\maven\lib\maven3\bin\mvn.cmd" set "maven=%%I\plugins\maven\lib\maven3\bin\mvn.cmd"
    )
)
set "out=results-api\target\replay-check"
if not exist "%out%" mkdir "%out%"
set "copyDeps=org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies"
for %%M in (ug31-cloud-ids results-api ingestion) do (
    if "%%M"=="ug31-cloud-ids" (
        call "%maven%" -B -ntp -f %%M/pom.xml %copyDeps% "-DoutputDirectory=%CD%\%out%\%%M" -DincludeScope=runtime
    ) else (
        call "%maven%" -B -ntp -f %%M/pom.xml compile %copyDeps% "-DoutputDirectory=%CD%\%out%\%%M" -DincludeScope=runtime
    )
    if errorlevel 1 exit /b 1
)
set "cp=%out%;ingestion\target\classes;results-api\target\classes;%out%\ug31-cloud-ids\*;%out%\results-api\*;%out%\ingestion\*"
rem javac argument files use forward slashes for quoted Windows paths.
> "%out%\sources.txt" (for /r "ug31-cloud-ids\src\main\java" %%F in (*.java) do (
    set "source=%%F"
    setlocal enabledelayedexpansion
    echo "!source:\=/!"
    endlocal
))
javac --release 17 -encoding UTF-8 -cp "%cp%" -d "%out%" @"%out%\sources.txt" results-api/src/it/java/ids/results/LocalReplayCheck.java
if errorlevel 1 exit /b 1
java -Xmx256m -XX:ActiveProcessorCount=2 -cp "%cp%" ids.results.LocalReplayCheck "%runId%"
set "result=%errorlevel%"
popd
exit /b %result%
