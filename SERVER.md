# Запуск на Linux-сервере

Для Ubuntu 24.04 / Debian с пакетами OpenJDK 21 и systemd. На Windows используйте `start.cmd`. Бот использует исходящие соединения к Telegram: домен, HTTPS-сертификат и открытие входящего порта не нужны.

## 1. Установить Java и скачать проект

```bash
sudo apt update
sudo apt install -y openjdk-21-jdk git nano
git clone https://github.com/shablnskliy/belkiny-cashier-bot.git
cd belkiny-cashier-bot
bash build.sh
```

Репозиторий приватный. При запросе GitHub введите свой логин, вместо пароля — персональный токен с доступом на чтение этого репозитория. Токен не вставляйте в URL или команды. Можно также клонировать по SSH, если на сервере уже настроен SSH-ключ GitHub.

`build.sh` компилирует Java с `--release 21`, запускает 114 проверки и создаёт `build/cashier-bot-server.jar`. Библиотеки уже находятся в `lib/`: Maven и загрузка зависимостей при сборке не нужны. Скрипты запускайте через `bash`, поэтому `chmod +x` не требуется.

## 2. Настроить бота

```bash
(umask 077; cp -n config.example.properties config.properties)
nano config.properties
```

Заполните:

```properties
bot.token=ВАШ_ТОКЕН_ОТ_BOTFATHER
admin.ids=
catalog.file=products.json
```

Строку `admin.ids` можно оставить пустой или удалить. Кассирам не нужно указывать ID: после `/start` бот предлагает четыре имени — **Настя, Влада, Алена, Даниил**. Все четыре профиля по умолчанию имеют одинаковые права. Выбор пользователя сохраняется и записывается в смены и отчёты.

Каталог `products.json` уже заполнен по списку пользователя: 20 пирогов и 6 позиций выпечки. Напитки и десерты исключены. Нарезка — половины и четверти; половина стоит как две четверти. У судака пока не уточнена цена четверти, поэтому половина и четверть имеют цену `null` и не продаются. Полная таблица — `catalog-review.md`.

## 3. Проверить вручную

```bash
bash start.sh
```

После запуска напишите боту `/start`. В таком режиме Ctrl+C, закрытие SSH-сессии или перезагрузка сервера остановят процесс. Для постоянной работы используйте службу ниже. Не запускайте одновременно бота на компьютере и на сервере с одним токеном.

## 4. Постоянная работа и автозапуск

Если уже начали вести реальные продажи в ручном режиме, сначала остановите бота и перенесите его папку `data` в `/opt/belkiny-cashier-bot/data` при выключенной службе. Установщик не переносит и не заменяет существующую базу автоматически.

Из папки проекта после остановки ручного запуска:

```bash
sudo bash install-service.sh
sudo systemctl status belkiny-cashier-bot --no-pager
sudo journalctl -u belkiny-cashier-bot -n 50 --no-pager
```

Установщик создаёт отдельного пользователя `belkiny-bot`, копирует программу в `/opt/belkiny-cashier-bot` и включает автозапуск через systemd. Служба продолжает работать после закрытия SSH. Для неё токен укажите в `config.properties`: переменные вашей SSH-сессии служба не наследует.

После установки **рабочие** настройки и каталог находятся в `/opt/belkiny-cashier-bot`, а база — в `/opt/belkiny-cashier-bot/data/cashier.sqlite`. Изменения копии в скачанном репозитории автоматически в работающую службу не попадают.

```bash
# Изменить настройки доступа или токен:
sudo nano /opt/belkiny-cashier-bot/config.properties
sudo systemctl restart belkiny-cashier-bot

# Изменить каталог и цены:
sudo nano /opt/belkiny-cashier-bot/products.json
# Затем администратор пишет боту /reload между сменами.

# Остановить / запустить:
sudo systemctl stop belkiny-cashier-bot
sudo systemctl start belkiny-cashier-bot
```

## Обновление программы

Из папки скачанного репозитория:

```bash
git pull --ff-only
bash build.sh
sudo bash install-service.sh
sudo systemctl status belkiny-cashier-bot --no-pager
```

Повторная установка обновляет программу, сохраняя установленную базу, настройки и каталог. Копии `products.json` и `config.properties` в `/opt` редактируйте отдельно.

Чтобы применить обновлённый ассортимент из репозитория в установленной службе, между сменами сохраните копию старого файла и перенесите новый:

```bash
sudo cp /opt/belkiny-cashier-bot/products.json "/opt/belkiny-cashier-bot/products.json.bak-$(date +%Y%m%d-%H%M%S)"
sudo install -m 640 -o root -g belkiny-bot products.json /opt/belkiny-cashier-bot/products.json
```

После этого напишите боту `/reload` и подтвердите замену ассортимента. База, продажи и остатки сохраняются; убранные позиции снимаются с продажи. Такой импорт может отменить ручные изменения ассортимента и цен, сделанные в Telegram. Для обычного обновления программы достаточно `git pull --ff-only`, сборки и перезапуска; `/reload` не нужен.

Цены, добавление и удаление товаров выполняются кнопкой **Товары и цены** в боте. Изменения хранятся в базе и сохраняются после перезапуска службы. Файл `products.json` — стартовый каталог и источник для явного импорта.

## Резервная копия

Сначала остановите службу, затем сохраните всю папку `data`:

```bash
sudo systemctl stop belkiny-cashier-bot
sudo tar -czf "belkiny-data-$(date +%Y%m%d-%H%M%S).tar.gz" -C /opt/belkiny-cashier-bot data
sudo systemctl start belkiny-cashier-bot
```

## Проверки

Код Java ранее прошёл сборку на JDK 21 и 114 сценария учёта. Серверные скрипты проверены чтением; запустить Bash в текущей среде Windows не удалось. Сборку через `build.sh`, установку systemd на Linux и соединение с Telegram нужно проверить на вашем сервере с настроенным токеном.
