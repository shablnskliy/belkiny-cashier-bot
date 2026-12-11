import java.sql.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.math.BigDecimal;

/** One connection, one process, serialized transactions. Money is integer kopecks. */
final class Store implements AutoCloseable {
  final Connection db;
  Store(String path) throws Exception {
    db=DriverManager.getConnection("jdbc:sqlite:"+path);
    exec("PRAGMA foreign_keys=ON"); exec("PRAGMA journal_mode=WAL"); exec("PRAGMA busy_timeout=5000");
    for(String sql:List.of(
      "CREATE TABLE IF NOT EXISTS products(id TEXT PRIMARY KEY,name TEXT NOT NULL,kind TEXT NOT NULL CHECK(kind IN ('whole','piece','small')),price INTEGER CHECK(price>0),parent TEXT REFERENCES products(id),pieces INTEGER NOT NULL DEFAULT 0)",
      "CREATE TABLE IF NOT EXISTS stock(product TEXT PRIMARY KEY REFERENCES products(id),qty INTEGER NOT NULL CHECK(qty>=0))",
      "CREATE TABLE IF NOT EXISTS shifts(id INTEGER PRIMARY KEY,owner INTEGER NOT NULL,name TEXT NOT NULL,opened TEXT NOT NULL,closed TEXT,comment TEXT)",
      "CREATE UNIQUE INDEX IF NOT EXISTS one_shift ON shifts((1)) WHERE closed IS NULL",
      "CREATE TABLE IF NOT EXISTS counts(shift INTEGER REFERENCES shifts(id),product TEXT REFERENCES products(id),opening INTEGER NOT NULL,expected INTEGER,actual INTEGER,PRIMARY KEY(shift,product))",
      "CREATE TABLE IF NOT EXISTS moves(id INTEGER PRIMARY KEY,shift INTEGER REFERENCES shifts(id),actor INTEGER NOT NULL,product TEXT REFERENCES products(id),kind TEXT NOT NULL,delta INTEGER NOT NULL,price INTEGER NOT NULL DEFAULT 0,comment TEXT NOT NULL,created TEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS deliveries(id INTEGER PRIMARY KEY,product TEXT REFERENCES products(id),qty INTEGER NOT NULL CHECK(qty>0),sender INTEGER NOT NULL,created TEXT NOT NULL,accepted_shift INTEGER REFERENCES shifts(id))",
      "CREATE TABLE IF NOT EXISTS sessions(actor INTEGER PRIMARY KEY,value TEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS cashiers(id TEXT PRIMARY KEY,name TEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS cashier_sessions(actor INTEGER PRIMARY KEY,cashier TEXT NOT NULL REFERENCES cashiers(id))",
      "CREATE TABLE IF NOT EXISTS processed(id INTEGER PRIMARY KEY)",
      "CREATE TABLE IF NOT EXISTS outbox(id INTEGER PRIMARY KEY,chat INTEGER NOT NULL,payload TEXT NOT NULL,sent INTEGER NOT NULL DEFAULT 0)"
    )) exec(sql);
    for(var cashier:Map.of("nastya","Настя","vlada","Влада","alena","Алена","daniil","Даниил").entrySet())
      exec("INSERT OR IGNORE INTO cashiers(id,name) VALUES(?,?)",cashier.getKey(),cashier.getValue());
  }
  interface Work<T>{T run() throws Exception;}
  synchronized <T>T tx(Work<T> work) throws Exception {
    db.setAutoCommit(false);
    try {T value=work.run();db.commit();return value;}
    catch(Exception e){db.rollback();throw e;}
    finally{db.setAutoCommit(true);}
  }
  void exec(String sql,Object...args) throws SQLException {try(var p=db.prepareStatement(sql)){bind(p,args);p.execute();}}
  static void bind(PreparedStatement p,Object[] args)throws SQLException{for(int i=0;i<args.length;i++)p.setObject(i+1,args[i]);}
  List<Map<String,Object>> rows(String sql,Object...args)throws SQLException{
    try(var p=db.prepareStatement(sql)){bind(p,args);try(var r=p.executeQuery()){
      var list=new ArrayList<Map<String,Object>>();while(r.next()){var m=new LinkedHashMap<String,Object>();for(int i=1;i<=r.getMetaData().getColumnCount();i++)m.put(r.getMetaData().getColumnLabel(i),r.getObject(i));list.add(m);}return list;
    }}
  }
  Map<String,Object> one(String sql,Object...args)throws SQLException{var r=rows(sql,args);return r.isEmpty()?null:r.getFirst();}
  static long n(Object o){return o==null?0:((Number)o).longValue();}
  long scalar(String sql,Object...args)throws SQLException {var r=one(sql,args);return r==null?0:n(r.values().iterator().next());}
  static String now(){return OffsetDateTime.now(ZoneId.of("Asia/Yekaterinburg")).toString();}
  static void require(boolean b,String message){if(!b)throw new IllegalArgumentException(message);}
  static long money(String s){try{long n=new BigDecimal(s.trim().replace(',','.')).movePointRight(2).longValueExact();require(n>0&&n<=100_000_000,"Цена должна быть от 0,01 до 1 000 000 ₽.");return n;}catch(ArithmeticException|NumberFormatException e){throw new IllegalArgumentException("Укажите цену в рублях, например 850 или 95,50.");}}
  static int qty(String s){try{int n=Integer.parseInt(s.trim());require(n>0&&n<=100000,"Количество: целое число от 1 до 100000.");return n;}catch(NumberFormatException e){throw new IllegalArgumentException("Укажите целое количество.");}}
  static String rub(long k){return BigDecimal.valueOf(k,2).toPlainString()+" ₽";}
  Map<String,Object> product(String id)throws Exception{var p=one("SELECT * FROM products WHERE id=?",id);require(p!=null,"Товар не найден.");return p;}
  long stock(String id)throws SQLException{return scalar("SELECT qty FROM stock WHERE product=?",id);}
  Map<String,Object> shift()throws SQLException{return one("SELECT * FROM shifts WHERE closed IS NULL");}
  long ownShift(long actor)throws Exception{var s=shift();require(s!=null,"Сначала откройте смену.");require(n(s.get("owner"))==actor,"Смена открыта другим кассиром.");return n(s.get("id"));}
  long open(long actor,String name)throws Exception{
    require(shift()==null,"Смена уже открыта. Сначала закройте текущую.");
    exec("INSERT INTO shifts(owner,name,opened) VALUES(?,?,?)",actor,name,now());long id=scalar("SELECT last_insert_rowid()");
    exec("INSERT INTO counts(shift,product,opening) SELECT ?,product,qty FROM stock",id);return id;
  }
  void move(long sid,long actor,String product,String kind,int delta,long price,String comment)throws Exception{
    require(stock(product)+delta>=0,"Недостаточно товара. Доступно: "+stock(product));
    require(stock(product)+delta<=1_000_000,"Превышен допустимый остаток.");
    exec("INSERT OR IGNORE INTO counts(shift,product,opening) VALUES(?,?,0)",sid,product);
    exec("UPDATE stock SET qty=qty+? WHERE product=?",delta,product);
    exec("INSERT INTO moves(shift,actor,product,kind,delta,price,comment,created) VALUES(?,?,?,?,?,?,?,?)",sid,actor,product,kind,delta,price,comment,now());
  }
  void sale(long actor,String id,int q)throws Exception{qty(Integer.toString(q));var p=product(id);require(p.get("price")!=null,"Администратор ещё не указал цену.");move(ownShift(actor),actor,id,"sale",-q,n(p.get("price")),"");}
  void writeoff(long actor,String id,int q,String reason)throws Exception{qty(Integer.toString(q));require(!reason.isBlank(),"Нужна причина списания.");product(id);move(ownShift(actor),actor,id,"writeoff",-q,0,reason);}
  void cut(long actor,String id,int q)throws Exception{
    qty(Integer.toString(q));
    long sid=ownShift(actor);var child=one("SELECT * FROM products WHERE parent=?",id);
    require(child!=null,"Для товара не настроены кусочки.");int pieces=(int)n(child.get("pieces"));require(pieces>=2,"Не настроено число кусочков.");
    require(stock(id)>=q,"Недостаточно целых пирогов.");
    move(sid,actor,id,"cut",-q,0,"Нарезка: "+pieces+" кусочков из пирога");
    move(sid,actor,child.get("id").toString(),"cut",Math.multiplyExact(q,pieces),0,"Из "+id);
  }
  void send(long actor,String id,int q)throws Exception{qty(Integer.toString(q));product(id);exec("INSERT INTO deliveries(product,qty,sender,created) VALUES(?,?,?,?)",id,q,actor,now());}
  void accept(long actor,long id)throws Exception{
    long sid=ownShift(actor);var d=one("SELECT * FROM deliveries WHERE id=? AND accepted_shift IS NULL",id);require(d!=null,"Поставка уже принята или не найдена.");
    move(sid,actor,d.get("product").toString(),"receipt",(int)n(d.get("qty")),0,"Поставка №"+id);
    exec("UPDATE deliveries SET accepted_shift=? WHERE id=?",sid,id);
  }
  List<Map<String,Object>> inventory()throws Exception{return rows("SELECT p.*,s.qty FROM products p JOIN stock s ON s.product=p.id ORDER BY p.name,p.kind");}
  void close(long actor,Map<String,Object> actual,String reason)throws Exception{
    long sid=ownShift(actor);var inv=inventory();require(actual.size()==inv.size(),"Список товаров изменился. Начните закрытие заново.");
    boolean diff=false;for(var p:inv){String id=p.get("id").toString();require(actual.containsKey(id),"Пересчитайте все товары.");long a=n(actual.get(id));require(a>=0&&a<=1000000,"Некорректный остаток.");if(a!=n(p.get("qty")))diff=true;}
    require(!diff||!reason.isBlank(),"Для расхождений нужен комментарий.");
    for(var p:inv){String id=p.get("id").toString();long a=n(actual.get(id)),expected=n(p.get("qty"));
      exec("INSERT OR IGNORE INTO counts(shift,product,opening) VALUES(?,?,0)",sid,id);
      exec("UPDATE counts SET expected=?,actual=? WHERE shift=? AND product=?",expected,a,sid,id);
      if(a!=expected)move(sid,actor,id,"adjust",(int)(a-expected),0,reason);
    }
    exec("UPDATE shifts SET closed=?,comment=? WHERE id=?",now(),reason,sid);
  }
  String report(long sid)throws Exception{
    var s=one("SELECT * FROM shifts WHERE id=?",sid);require(s!=null,"Смена не найдена.");var b=new StringBuilder("Смена №"+sid+" · "+s.get("name")+"\nОткрыта: "+s.get("opened")+"\nЗакрыта: "+Objects.toString(s.get("closed"),"ещё открыта")+"\n");
    b.append("Выручка: ").append(rub(scalar("SELECT COALESCE(SUM(-delta*price),0) FROM moves WHERE shift=? AND kind='sale'",sid))).append("\n");
    for(var p:rows("SELECT c.*,p.name,p.kind FROM counts c JOIN products p ON p.id=c.product WHERE shift=? ORDER BY p.name,p.kind",sid)){
      String id=p.get("product").toString();b.append("\n").append(label(p)).append(": начало ").append(p.get("opening"));
      for(var m:rows("SELECT kind,SUM(delta) AS qty FROM moves WHERE shift=? AND product=? GROUP BY kind",sid,id))b.append("; ").append(kind(m.get("kind").toString())).append(" ").append(m.get("qty"));
      b.append("; расчёт ").append(p.get("expected")==null?stock(id):p.get("expected"));
      if(p.get("actual")!=null)b.append("; факт ").append(p.get("actual")).append("; разница ").append(n(p.get("actual"))-n(p.get("expected")));
    }
    for(var m:rows("SELECT p.name,m.kind,m.delta,m.comment FROM moves m JOIN products p ON p.id=m.product WHERE m.shift=? AND m.kind IN ('writeoff','adjust') ORDER BY m.id",sid))b.append("\n").append(kind(m.get("kind").toString())).append(": ").append(m.get("name")).append(" ").append(m.get("delta")).append(" — ").append(m.get("comment"));
    if(s.get("comment")!=null)b.append("\nКомментарий: ").append(s.get("comment"));return b.toString();
  }
  static String kind(String k){return switch(k){case "sale"->"продажи";case "receipt"->"приход";case "cut"->"нарезка";case "writeoff"->"списание";case "adjust"->"корректировка";default->k;};}
  static String label(Map<String,Object> p){return p.get("name")+switch(p.get("kind").toString()){case "whole"->" · целый";case "piece"->" · кусочек";default->" · штука";};}
  @SuppressWarnings("unchecked") void catalog(Path path)throws Exception{
    var list=(List<Object>)Json.parse(Files.readString(path));var ids=new HashSet<String>();
    for(Object o:list){var p=(Map<String,Object>)o;String id=p.get("id").toString(),name=p.get("name").toString(),kind=p.get("kind").toString();
      require(id.matches("[a-z0-9_-]{1,30}")&&ids.add(id),"Неверный или повторный id: "+id);require(!name.isBlank()&&name.length()<=80,"Название: 1–80 символов.");require(Set.of("whole","piece","small").contains(kind),"Неизвестный вид товара.");
      String parent=(String)p.get("parent");int pieces=(int)n(p.get("pieces"));
      if(kind.equals("piece")){require(parent!=null&&!parent.equals(id)&&pieces>=2&&pieces<=100,"У кусочка нужны parent и pieces (2–100).");var par=product(parent);require(par.get("kind").equals("whole"),"Родитель кусочка должен быть целым пирогом.");require(scalar("SELECT COUNT(*) FROM products WHERE parent=? AND id<>?",parent,id)==0,"У пирога уже есть вид кусочков.");}
      else require(parent==null,"parent допустим только у кусочка.");
      var old=one("SELECT * FROM products WHERE id=?",id);if(old!=null)require(old.get("kind").equals(kind)&&Objects.equals(old.get("parent"),parent)&&n(old.get("pieces"))==pieces,"После создания нельзя менять тип/нарезку товара: создайте новый id.");
      Long price=p.get("price")==null?null:money(p.get("price").toString());
      exec("INSERT INTO products(id,name,kind,price,parent,pieces) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,price=excluded.price",id,name,kind,price,parent,pieces);
      exec("INSERT OR IGNORE INTO stock(product,qty) VALUES(?,0)",id);
    }
  }
  @Override public void close()throws SQLException{db.close();}
}
