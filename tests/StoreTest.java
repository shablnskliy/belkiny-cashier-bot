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
    Path fractions=dir.resolve("fractions.json");Files.writeString(fractions,"""
      [{"id":"pie","name":"Пирог","kind":"whole","price":1200},
       {"id":"half","name":"Пирог","kind":"piece","parent":"pie","pieces":2,"price":999},
       {"id":"quarter","name":"Пирог","kind":"piece","parent":"pie","pieces":4,"price":300}]
      """);
    try(var s=new Store(":memory:")){
      s.tx(()->{s.catalog(fractions);s.open(10,"Настя");s.send(1,"pie",3);s.accept(10,1);return null;});
      check(Store.n(s.product("half").get("price"))==60000,"half price derived from two quarters at import");
      check(s.cutTargets("pie").size()==2&&s.cutTargets("half").size()==1&&s.cutTargets("quarter").isEmpty(),"valid fraction cutting choices");
      bad(s,()->{s.cut(10,"pie",1);return null;});
      s.tx(()->{s.cut(10,"pie","half",1);s.cut(10,"half","quarter",1);s.cut(10,"pie","quarter",1);return null;});
      check(s.stock("pie")==1&&s.stock("half")==1&&s.stock("quarter")==6,"mixed half and quarter balances");
      check(s.stock("pie")*4+s.stock("half")*2+s.stock("quarter")==12,"cut conserves total pie quantity");
      bad(s,()->{s.cut(10,"quarter","half",1);return null;});bad(s,()->{s.cut(10,"half","pie",1);return null;});
      s.tx(()->{s.sale(10,"half",1);s.sale(10,"quarter",1);return null;});
      check(s.scalar("SELECT SUM(-delta*price) FROM moves WHERE kind='sale'")==90000,"fraction sale revenue");
      s.tx(()->{s.setPrice("quarter",35000);return null;});check(Store.n(s.product("half").get("price"))==70000,"quarter price updates half automatically");
      check(s.report(1).contains("900.00")&&s.report(1).contains("четверть"),"fraction names and historic prices in report");
      bad(s,()->{s.setPrice("half",12345);return null;});
      var bot=new Bot(s,Set.of(),fractions);message(bot,10,"Настя");
      message(bot,10,"Нарезать пирог");callback(bot,10,"ppie");check(bot.session(10).get("step").equals("cut_target"),"UI asks half or quarter");
      callback(bot,10,"thalf");message(bot,10,"1");callback(bot,10,"yes");check(s.stock("pie")==0&&s.stock("half")==2,"UI whole to halves");
      message(bot,10,"Нарезать пирог");callback(bot,10,"phalf");message(bot,10,"1");callback(bot,10,"yes");check(s.stock("half")==1&&s.stock("quarter")==7,"UI half to quarters");
      s.tx(()->{s.close(10,new LinkedHashMap<>(Map.of("pie",0,"half",1,"quarter",7)),"");return null;});
      check(s.stock("half")==1&&s.stock("quarter")==7,"fraction actual count closes without adjustments");
      // Reimport removes a SKU from menus, while preserving all stock and historical transactions.
      s.tx(()->{s.catalog(catalog);return null;});
      check(Store.n(s.product("half").get("active"))==0&&s.stock("half")==1,"removed SKU keeps stock");
      check(s.inventory().stream().anyMatch(p->p.get("id").equals("half")),"removed SKU with stock remains visible");
      check(!s.report(1).isBlank(),"removed SKU keeps old report");
      s.tx(()->{s.open(10,"Настя");s.writeoff(10,"half",1,"Снято с продажи");return null;});
      check(s.inventory().stream().anyMatch(p->p.get("id").equals("half")),"depleted removed SKU still counted until shift closes");
      var actual=new LinkedHashMap<String,Object>();for(var p:s.inventory())actual.put(p.get("id").toString(),p.get("qty"));
      s.tx(()->{s.close(10,actual,"");return null;});
      check(s.inventory().stream().noneMatch(p->p.get("id").equals("half")),"depleted removed SKU hidden after shift closes");
    }
    try(var s=new Store(":memory:")){
      s.tx(()->{s.catalog(Path.of("products.json"));return null;});
      check(s.inventory().size()==66,"production catalogue contains exactly 66 SKUs");
      check(s.scalar("SELECT COUNT(*) FROM products WHERE kind='whole' AND active=1")==20,"twenty production pies");
      check(s.scalar("SELECT COUNT(*) FROM products WHERE kind='small' AND active=1")==6,"six pastries; no desserts or drinks");
      check(Store.n(s.product("cheeseburger").get("price"))==130000&&Store.n(s.product("cheeseburger_half").get("price"))==70000&&Store.n(s.product("cheeseburger_quarter").get("price"))==35000,"production selected price column and half rule");
      check(s.product("zander_half").get("price")==null&&s.product("zander_quarter").get("price")==null,"missing quarter does not create a free sale");
      check(Store.n(s.product("curd_raspberry").get("price"))==120000&&Store.n(s.product("curd_raspberry_half").get("price"))==60000,"user supplied raspberry prices");
    }
    // Migration from the original schema without the active column preserves quantity and rows.
    Path legacy=dir.resolve("legacy.sqlite");
    try(var connection=java.sql.DriverManager.getConnection("jdbc:sqlite:"+legacy);var query=connection.createStatement()){
      query.execute("CREATE TABLE products(id TEXT PRIMARY KEY,name TEXT NOT NULL,kind TEXT NOT NULL,price INTEGER,parent TEXT,pieces INTEGER NOT NULL DEFAULT 0)");
      query.execute("INSERT INTO products VALUES('legacy','Old pie','whole',10000,NULL,0)");
      query.execute("CREATE TABLE stock(product TEXT PRIMARY KEY,qty INTEGER NOT NULL)");query.execute("INSERT INTO stock VALUES('legacy',2)");
    }
    try(var s=new Store(legacy.toString())){check(s.stock("legacy")==2&&Store.n(s.product("legacy").get("active"))==1,"legacy schema migration preserves inventory");}
    Path managementDb=dir.resolve("management.sqlite");String createdPie;
    try(var s=new Store(managementDb.toString())){
      s.tx(()->{s.catalog(fractions);return null;});var bot=new Bot(s,Set.of(),fractions);message(bot,9001,"Настя");
      message(bot,9001,"Товары и цены");callback(bot,9001,"edit");message(bot,9001,"Пирог");callback(bot,9001,"phalf");
      check(bot.session(9001).get("product").equals("quarter"),"editing half redirects to quarter");
      message(bot,9001,"350");check(Store.n(s.product("quarter").get("price"))==30000,"price changes only after confirmation");
      callback(bot,9001,"yes");check(Store.n(s.product("quarter").get("price"))==35000&&Store.n(s.product("half").get("price"))==70000,"price editing dialog and derived half");
      check(s.scalar("SELECT COUNT(*) FROM product_changes WHERE action='price' AND cashier='Настя'")==1,"price audit stores cashier");
      message(bot,9001,"Товары и цены");callback(bot,9001,"add");callback(bot,9001,"whole");message(bot,9001,"Новый пирог");message(bot,9001,"1400");message(bot,9001,"400");
      createdPie=bot.session(9001).get("product").toString();check(s.one("SELECT id FROM products WHERE id=?",createdPie)==null,"add does not mutate before confirmation");
      String addConfirmation=bot.cb(bot.session(9001),"yes");var addUpdate=update(++sequence,9001,null,addConfirmation);bot.handle(addUpdate);bot.handle(addUpdate);bot.handle(update(++sequence,9001,null,addConfirmation));
      check(s.scalar("SELECT COUNT(*) FROM products WHERE id=? OR parent=?",createdPie,createdPie)==3,"one new pie creates whole half quarter exactly once");
      check(Store.n(s.product(createdPie+"_half").get("price"))==80000&&s.stock(createdPie)==0,"new pie derived price and zero stock");
      check(s.scalar("SELECT COUNT(*) FROM product_changes WHERE action='add'")==1,"add audit exactly once");
      message(bot,9001,"Товары и цены");callback(bot,9001,"add");callback(bot,9001,"small");message(bot,9001,"Новая булочка");message(bot,9001,"95,50");String bun=bot.session(9001).get("product").toString();callback(bot,9001,"yes");
      check(s.product(bun).get("kind").equals("small")&&Store.n(s.product(bun).get("price"))==9550,"new pastry price and type");
      message(bot,9001,"Товары и цены");callback(bot,9001,"add");callback(bot,9001,"small");message(bot,9001,"  НОВАЯ   БУЛОЧКА  ");check(bot.session(9001).get("step").equals("add_name"),"duplicate normalized name rejected");
      message(bot,9001,"Отмена");message(bot,9001,"Товары и цены");callback(bot,9001,"add");callback(bot,9001,"whole");message(bot,9001,"Только целый");message(bot,9001,"1500");message(bot,9001,"-");String wholeOnly=bot.session(9001).get("product").toString();callback(bot,9001,"yes");
      check(s.product(wholeOnly+"_quarter").get("price")==null,"optional portions without price remain blocked");
      s.tx(()->{s.open(9001,"Настя");s.send(9001,createdPie,2);s.accept(9001,1);s.sale(9001,createdPie,1);return null;});
      message(bot,9001,"Товары и цены");callback(bot,9001,"archive");message(bot,9001,"Новый пирог");callback(bot,9001,"p"+createdPie);
      check(Store.n(s.product(createdPie).get("active"))==1,"delete waits for confirmation");
      callback(bot,9001,"yes");check(s.scalar("SELECT COUNT(*) FROM products WHERE (id=? OR parent=?) AND active=1",createdPie,createdPie)==0,"archive removes whole family");
      check(s.stock(createdPie)==1&&s.report(1).contains("1400.00"),"archive preserves stock and historic revenue");
      bad(s,()->{s.sale(9001,createdPie,1);return null;});bad(s,()->{s.send(9001,createdPie,1);return null;});
      message(bot,9001,"Продать");var choices=bot.products(bot.session(9001));check(choices.buttons().stream().flatMap(List::stream).noneMatch(b->b.get("callback_data").endsWith(":p"+createdPie)),"archived product absent from sales choices");
      message(bot,9001,"Списать");callback(bot,9001,"p"+createdPie);message(bot,9001,"1");message(bot,9001,"Снято с ассортимента");callback(bot,9001,"yes");check(s.stock(createdPie)==0,"archived stock can be written off");
      message(bot,9001,"Закрыть смену");
      bad(s,()->{s.addProduct(9002,"another","Ещё один","small",10000,null);return null;});
      bad(s,()->{s.archiveProduct(9002,bun);return null;});
      s.tx(()->{s.changePrice(9002,bun,10000);return null;});check(Store.n(s.product(bun).get("price"))==10000,"price may change during count; quantities unaffected");
      message(bot,9001,"Отмена");s.tx(()->{s.send(9001,bun,1);return null;});bad(s,()->{s.archiveProduct(9001,bun);return null;});
      check(Store.n(s.product(bun).get("active"))==1,"pending receipt prevents deletion");
      var restricted=new Bot(s,Set.of(1L),fractions);message(restricted,9001,"Товары и цены");check(!restricted.session(9001).getOrDefault("step","").equals("manage"),"optional owner restriction applies to management");
    }
    try(var s=new Store(managementDb.toString())){
      check(s.one("SELECT id FROM products WHERE id=?",createdPie)!=null&&Store.n(s.product(createdPie).get("active"))==0,"added and deleted products persist across restart");
      check(Store.n(s.product("quarter").get("price"))==35000,"edited price persists across restart");
      check(s.scalar("SELECT COUNT(*) FROM product_changes WHERE action='archive'")==1,"archive audit persists exactly once");
    }
    try(var s=new Store(":memory:")){
      s.tx(()->{s.catalog(fractions);s.setPrice("quarter",35000);return null;});var bot=new Bot(s,Set.of(),fractions);message(bot,9101,"Влада");
      message(bot,9101,"/reload");check(Store.n(s.product("quarter").get("price"))==35000,"file import does not silently erase manual prices");
      message(bot,9101,"Отмена");check(Store.n(s.product("quarter").get("price"))==35000,"cancelling import preserves edits");
      message(bot,9101,"/reload");callback(bot,9101,"yes");check(Store.n(s.product("quarter").get("price"))==30000,"explicit confirmed import replaces prices");
      check(s.scalar("SELECT COUNT(*) FROM product_changes WHERE action='import'")==1,"confirmed import is audited");
    }
    System.out.println("PASS: "+checks+" checks, SQLite and Telegram dialog simulation (no real Telegram connection). Temporary DB: "+db);
  }
}
