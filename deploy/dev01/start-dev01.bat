@echo off
setlocal
cd /d "%~dp0"
if not defined LOCALAPPDATA exit /b 1
java "-Dsquares.dataDir=%LOCALAPPDATA%\Squares-dev01" "-Dsquares.api.base-uri=https://squares.devandbyte.com/api/v1" "-Dsquares.oidc.issuer=https://squares.devandbyte.com/auth/realms/squares" "-Dsquares.oidc.client-id=squares-desktop" -jar squares.jar
if errorlevel 1 pause
