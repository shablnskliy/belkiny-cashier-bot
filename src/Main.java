import java.net.*;
import java.net.http.*;
import java.time.*;
import java.nio.file.*;
import java.util.*;
import java.nio.channels.*;

public final class Main {
  final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
  final String token;
  Main(String token){this.token=token;}
  static final class TelegramError extends java.io.IOException {
    final long code,retry;TelegramError(long code,long retry){super("Telegram API error "+code);this.code=code;this.retry=retry;}
  }
  Map<String,Object> api(String method,Object data)throws Exception{
    var req=HttpRequest.newBuilder(URI.create("https://api.telegram.org/bot"+token+"/"+method)).timeout(Duration.ofSeconds(50)).header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(Json.stringify(data))).build();
    var response=http.send(req,HttpResponse.BodyHandlers.ofString());var body=Bot.obj(Json.parse(response.body()));
    if(!Boolean.TRUE.equals(body.get("ok"))){long retry=body.containsKey("parameters")?Store.n(Bot.obj(body.get("parameters")).get("retry_after")):0;throw new TelegramError(Store.n(body.get("error_code")),retry);}return body;
  }
  static Set<Long> ids(String value){var result=new HashSet<Long>();for(String id:value.split(","))if(!id.isBlank())result.add(Long.parseLong(id.trim()));return result;}
  void drain(Store s)throws Exception{for(var row:s.rows("SELECT * FROM outbox WHERE sent=0 ORDER BY id LIMIT 50")){
    try{api("sendMessage",Json.parse(row.get("payload").toString()));s.exec("UPDATE outbox SET sent=1 WHERE id=?",row.get("id"));}
    catch(TelegramError e){if(e.code==400||e.code==403){s.exec("UPDATE outbox SET sent=-1 WHERE id=?",row.get("id"));System.err.println("Ответ №"+row.get("id")+" не доставлен: Telegram "+e.code+". Операция сохранена в базе.");}else{if(e.retry>0)Thread.sleep(Math.min(e.retry,60)*1000);throw e;}}
  }}
  public static void main(String[] args)throws Exception{
    Path config=Path.of(args.length==0?"config.properties":args[0]);var p=new Properties();if(Files.exists(config))try(var reader=Files.newBufferedReader(config)){p.load(reader);}
    String token=System.getenv().getOrDefault("BOT_TOKEN",p.getProperty("bot.token","")).trim();
    if(!token.matches("[0-9]+:[A-Za-z0-9_-]+")){System.err.println("Укажите bot.token в config.properties (см. README.md).");System.exit(1);}
    var admins=ids(p.getProperty("admin.ids",""));if(admins.isEmpty())System.err.println("admin.ids пуст: доступна только команда /id. Получите ID, заполните настройки и перезапустите бота.");
    Files.createDirectories(Path.of("data"));
    // OS lock prevents two pollers racing over the same database.
    try(var channel=FileChannel.open(Path.of("data/bot.lock"),StandardOpenOption.CREATE,StandardOpenOption.WRITE);var lock=channel.tryLock()){
      if(lock==null)throw new IllegalStateException("Бот уже запущен.");
      try(var s=new Store("data/cashier.sqlite")){
        Path catalog=Path.of(p.getProperty("catalog.file","products.json"));if(s.scalar("SELECT COUNT(*) FROM products")==0)s.tx(()->{s.catalog(catalog);return null;});
        var bot=new Bot(s,admins,ids(p.getProperty("cashier.ids","")),catalog);var main=new Main(token);
        main.api("getMe",Map.of());main.api("deleteWebhook",Map.of("drop_pending_updates",false));
        System.out.println("Белкины пироги: бот запущен. Для остановки Ctrl+C.");
        while(!Thread.currentThread().isInterrupted()){
          try{main.drain(s);long offset=s.scalar("SELECT COALESCE(MAX(id),-1)+1 FROM processed");var response=main.api("getUpdates",Map.of("offset",offset,"timeout",25,"allowed_updates",List.of("message","callback_query")));
            for(Object u:(List<?>)response.get("result")){var update=Bot.obj(u);bot.handle(update);if(update.containsKey("callback_query"))try{main.api("answerCallbackQuery",Map.of("callback_query_id",Bot.obj(update.get("callback_query")).get("id")));}catch(Exception ignored){}main.drain(s);}
          }catch(InterruptedException e){Thread.currentThread().interrupt();}
          catch(Exception e){System.err.println(Store.now()+" · Ошибка "+e.getClass().getSimpleName()+". Повтор через 5 секунд. Подробности подключения и токен скрыты.");Thread.sleep(5000);}
        }
      }
    }
  }
}
