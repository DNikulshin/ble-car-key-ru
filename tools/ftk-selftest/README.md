# Самопроверка протокола FTK

Класс `FtkProtocol` не зависит от Android, поэтому его можно прогнать обычным JDK — без
телефона и блока. Проверяются примеры кадров из `PROTOCOL.md` проекта BtCarKey, разбор
ответа AUTH, AES-128-ECB (известный вектор) и сборка кадров из кусков.

```sh
mkdir -p /tmp/ftk && cp ../../app/src/main/java/ru/dnikulshin/blecarkey/FtkProtocol.java /tmp/ftk/
cp Test.java /tmp/ftk/ && cd /tmp/ftk
javac -d out FtkProtocol.java Test.java && java -cp out Test
```

Ожидаемый результат: все проверки `OK`, в конце «ВСЕ ПРОВЕРКИ ПРОЙДЕНЫ».
