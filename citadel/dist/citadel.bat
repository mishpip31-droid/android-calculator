@echo off
rem Запуск Цитадели: citadel --help
chcp 65001 >nul
java -Xmx3g -jar "%~dp0citadel.jar" %*
