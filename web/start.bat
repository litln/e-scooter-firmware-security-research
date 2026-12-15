@echo off
REM Fallback launcher if you're running from source instead of the packaged .exe.
REM Needs Node.js installed (https://nodejs.org).
node "%~dp0server.cjs"
pause
