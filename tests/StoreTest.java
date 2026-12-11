import java.nio.file.*;
import java.util.*;

public class StoreTest {
  static int checks;
  static void check(boolean b,String description){if(!b)throw new AssertionError(description);checks++;}
  static void bad(Store s,Store.Work<Void> w)throws Exception{boolean failed=false;try{s.tx(w);}catch(IllegalArgumentException e){failed=true;}check(failed,"operation must fail");}
  static long sequence=100;
  static void message(Bot bot,long actor,String text)throws Exception{bot.handle(update(++sequence,actor,text,null));}
  static void callback(Bot bot,long actor,String action)throws Exception{var st=bot.session(actor);bot.handle(update(++sequence,actor,null,bot.cb(st,action)));}
  static Map<String,Object> update(long id,long actor,String text,String data){
    var from=Map.of("id",actor,"first_name","Тест");var msg=Map.of("chat",Map.of("id",actor,"type","private"),"from",from,"text",text==null?"":text);
    return data==null?Map.of("update_id",id,"message",msg):Map.of("update_id",id,"callback_query",Map.of("id","cb"+id,"from",from,"message",msg,"data",data));
  }
  public static void main(String[] args)throws Exception{
    Path dir=Files.createTempDirectory("cashier-test-");Path catalog=dir.resolve("products.json");Path db=dir.resolve("test.sqlite");
    Files.writeString(catalog,"""
      [{"id":"pie","name":"Пирог","kind":"whole","price":900},
       {"id":"piece","name":"Пирог","kind":"piece","parent":"pie","pieces":8,"price":130},
       {"id":"bun","name":"Булочка","kind":"small","price":null}]
      """);
    try(var s=new Store(db.toString())){
      s.tx(()->{s.catalog(catalog);return null;});check(s.inventory().size()==3,"catalog import");
      bad(s,()->{s.sale(2,"pie",1);return null;});
      s.tx(()->{s.open(2,"Кассир");s.send(1,"pie",10);s.send(1,"bun",10);return null;});
      bad(s,()->{s.open(3,"Другой");return null;});bad(s,()->{s.accept(3,1);return null;});
      check(s.stock("pie")==0,"dispatch not accepted yet");
      s.tx(()->{s.accept(2,1);s.accept(2,2);return null;});
      bad(s,()->{s.accept(2,1);return null;});check(s.stock("pie")==10,"receipt exactly once");
      bad(s,()->{s.sale(2,"bun",1);return null;});bad(s,()->{s.sale(2,"pie",-1);return null;});
      s.tx(()->{s.sale(2,"pie",2);s.cut(2,"pie",2);s.sale(2,"piece",3);s.writeoff(2,"piece",1,"Подсох");return null;});
      check(s.stock("pie")==6&&s.stock("piece")==12,"whole and piece accounting");
      bad(s,()->{s.cut(2,"pie",100);return null;});check(s.stock("piece")==12,"failed cut rolls back");
      bad(s,()->{s.sale(2,"piece",13);return null;});bad(s,()->{s.writeoff(2,"pie",1,"");return null;});
      check(s.scalar("SELECT SUM(-delta*price) FROM moves WHERE kind='sale'")==219000,"revenue in kopecks");
      s.tx(()->{s.exec("UPDATE products SET price=100000 WHERE id='pie'");return null;});
      check(s.report(1).contains("2190.00"),"historic revenue does not change with price");
      Map<String,Object> actual=new LinkedHashMap<>(Map.of("pie",5,"piece",12,"bun",10));
      bad(s,()->{s.close(2,actual,"");return null;});check(s.shift()!=null&&s.stock("pie")==6,"failed close preserves shift");
      s.tx(()->{s.close(2,actual,"Недостача 1 пирога, пересчитано");return null;});
      check(s.shift()==null&&s.stock("pie")==5,"close reconciles actual stock");
      check(s.scalar("SELECT expected FROM counts WHERE shift=1 AND product='pie'")==6,"expected count snapshot");
      check(s.scalar("SELECT actual FROM counts WHERE shift=1 AND product='pie'")==5,"actual snapshot");
      s.tx(()->{s.open(3,"Следующий");return null;});check(s.scalar("SELECT opening FROM counts WHERE shift=2 AND product='pie'")==5,"stock carries over shifts");
      var bot=new Bot(s,Set.of(1L),catalog);
      message(bot,1,"Даниил");message(bot,3,"Алена");
      message(bot,3,"/price bun 60");check(s.product("bun").get("price")==null,"cashier cannot edit prices");
      message(bot,1,"/price bun 60,50");check(Store.n(s.product("bun").get("price"))==6050,"admin price editing");
      message(bot,99,"Продать");check(bot.session(99).get("step").equals("profile")&&bot.cashierName(99)==null,"profile must be selected before operations");
      message(bot,3,"Продать");callback(bot,3,"pbun");message(bot,3,"2");
      String confirm=bot.cb(bot.session(3),"yes");var upd=update(++sequence,3,null,confirm);bot.handle(upd);bot.handle(upd);
      check(s.stock("bun")==8,"same update does not repeat sale");bot.handle(update(++sequence,3,null,confirm));check(s.stock("bun")==8,"reused confirmation does not repeat sale");
      message(bot,3,"Продать");callback(bot,3,"ppie");message(bot,3,"100");callback(bot,3,"yes");check(s.stock("pie")==5,"invalid sale preserves stock");
      message(bot,3,"Отмена");message(bot,3,"Списать");callback(bot,3,"pbun");message(bot,3,"1");message(bot,3,"Повреждена упаковка");callback(bot,3,"yes");check(s.stock("bun")==7,"writeoff dialog");
      message(bot,1,"Отправить товар");callback(bot,1,"pbun");message(bot,1,"3");callback(bot,1,"yes");check(s.stock("bun")==7,"dispatch dialog waits for acceptance");
      message(bot,3,"Поставки");callback(bot,3,"d3");callback(bot,3,"yes");check(s.stock("bun")==10,"acceptance dialog");
      message(bot,3,"Нарезать пирог");callback(bot,3,"ppie");message(bot,3,"1");callback(bot,3,"yes");check(s.stock("pie")==4&&s.stock("piece")==20,"cut dialog");
      message(bot,3,"Закрыть смену");for(var p:s.inventory())message(bot,3,p.get("qty").toString());message(bot,3,"-");callback(bot,3,"yes");
      check(s.shift()==null,"closing dialog confirms");check(s.scalar("SELECT COUNT(*) FROM outbox WHERE chat=1")>0,"admin report queued");
      message(bot,3,"Открыть смену");message(bot,3,"Продать");callback(bot,3,"pbun");message(bot,3,"1");
      check(bot.session(3).get("step").equals("confirm"),"pending dialog is durable");
      // Force failure after the first stock movement: transaction must undo the whole cut.
      s.tx(()->{s.exec("UPDATE stock SET qty=1000000 WHERE product='piece'");return null;});
      bad(s,()->{s.cut(3,"pie",1);return null;});check(s.stock("pie")==4,"partial cut atomically rolled back");
    }
    try(var s=new Store(db.toString())){
      check(s.stock("bun")==10,"restart keeps stock");var bot=new Bot(s,Set.of(1L),catalog);check(bot.cashierName(3).equals("Алена"),"restart keeps selected cashier");callback(bot,3,"yes");check(s.stock("bun")==9,"restart resumes pending confirmation");
      check(s.scalar("SELECT COUNT(*) FROM moves WHERE kind='writeoff' AND comment<>''")==2,"writeoff reasons retained");
      check(Store.money("95,50")==9550,"decimal money exact");
      bad(s,()->{Store.money("0");return null;});bad(s,()->{Store.money("1.001");return null;});
      check(s.scalar("SELECT COUNT(*) FROM processed")>25,"updates persisted");
    }
    try(var s=new Store(":memory:")){
      s.tx(()->{s.catalog(catalog);return null;});var bot=new Bot(s,Set.of(),catalog);
      check(s.scalar("SELECT COUNT(*) FROM cashiers")==4,"exactly four named profiles");
      message(bot,1001,"/start");var prompt=s.one("SELECT payload FROM outbox ORDER BY id DESC LIMIT 1").get("payload").toString();
      check(List.of("Настя","Влада","Алена","Даниил").stream().allMatch(prompt::contains),"all four choice buttons present");
      callback(bot,1001,"user_nastya");check(bot.cashierName(1001).equals("Настя"),"select name without configured Telegram ID");
      message(bot,1001,"Открыть смену");check(s.shift().get("name").equals("Настя"),"shift report uses chosen name");
      message(bot,1001,"Сменить пользователя");check(!bot.session(1001).getOrDefault("step","").equals("profile"),"cannot switch during own shift");
      message(bot,2002,"/start");callback(bot,2002,"user_vlada");check(bot.cashierName(2002).equals("Влада"),"second chat has independent profile");
      message(bot,2002,"Открыть смену");check(s.shift().get("name").equals("Настя"),"second user cannot replace active shift");
      message(bot,1001,"Закрыть смену");for(var p:s.inventory())message(bot,1001,"0");message(bot,1001,"-");callback(bot,1001,"yes");
      message(bot,1001,"Сменить пользователя");callback(bot,1001,"user_alena");check(bot.cashierName(1001).equals("Алена"),"change profile after closing");
      message(bot,1001,"/price bun 70");check(Store.n(s.product("bun").get("price"))==7000,"all four profiles can manage goods when no owner restriction set");
      message(bot,3003,"Петя");check(bot.cashierName(3003)==null,"cannot add arbitrary fifth profile");
      callback(bot,3003,"user_daniil");check(bot.cashierName(3003).equals("Даниил"),"fourth named profile works");
    }
    System.out.println("PASS: "+checks+" checks, SQLite and Telegram dialog simulation (no real Telegram connection). Temporary DB: "+db);
  }
}
