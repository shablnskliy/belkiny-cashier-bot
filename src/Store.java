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
      "CREATE TABLE IF NOT EXISTS product_changes(id INTEGER PRIMARY KEY,actor INTEGER NOT NULL,cashier TEXT,action TEXT NOT NULL,product TEXT NOT NULL,old_value TEXT,new_value TEXT,created TEXT NOT NULL)",
      "CREATE TABLE IF NOT EXISTS processed(id INTEGER PRIMARY KEY)",
      "CREATE TABLE IF NOT EXISTS outbox(id INTEGER PRIMARY KEY,chat INTEGER NOT NULL,payload TEXT NOT NULL,sent INTEGER NOT NULL DEFAULT 0)"
    )) exec(sql);
    if(rows("PRAGMA table_info(products)").stream().noneMatch(r->"active".equals(r.get("name"))))
      exec("ALTER TABLE products ADD COLUMN active INTEGER NOT NULL DEFAULT 1");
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
    exec("INSERT INTO counts(shift,product,opening) SELECT ?,s.product,s.qty FROM stock s JOIN products p ON p.id=s.product WHERE p.active=1 OR s.qty>0",id);return id;
  }
  void move(long sid,long actor,String product,String kind,int delta,long price,String comment)throws Exception{
    require(stock(product)+delta>=0,"Недостаточно товара. Доступно: "+stock(product));
    require(stock(product)+delta<=1_000_000,"Превышен допустимый остаток.");
    exec("INSERT OR IGNORE INTO counts(shift,product,opening) VALUES(?,?,0)",sid,product);
    exec("UPDATE stock SET qty=qty+? WHERE product=?",delta,product);
    exec("INSERT INTO moves(shift,actor,product,kind,delta,price,comment,created) VALUES(?,?,?,?,?,?,?,?)",sid,actor,product,kind,delta,price,comment,now());
  }
  void sale(long actor,String id,int q)throws Exception{qty(Integer.toString(q));var p=product(id);require(n(p.get("active"))==1,"Позиция удалена из ассортимента.");require(p.get("price")!=null,"Администратор ещё не указал цену.");move(ownShift(actor),actor,id,"sale",-q,n(p.get("price")),"");}
  void writeoff(long actor,String id,int q,String reason)throws Exception{qty(Integer.toString(q));require(!reason.isBlank(),"Нужна причина списания.");product(id);move(ownShift(actor),actor,id,"writeoff",-q,0,reason);}
  void cut(long actor,String id,int q)throws Exception{
    var targets=cutTargets(id);require(targets.size()==1,"Выберите результат нарезки: половины или четверти.");
    cut(actor,id,targets.getFirst().get("id").toString(),q);
  }
  static int denominator(Map<String,Object> p){return p.get("kind").equals("whole")?1:(int)n(p.get("pieces"));}
  List<Map<String,Object>> cutTargets(String source)throws Exception{
    var p=product(source);if(n(p.get("active"))!=1||p.get("kind").equals("small"))return List.of();
    String parent=p.get("kind").equals("whole")?source:p.get("parent").toString();int denominator=denominator(p);
    return rows("SELECT * FROM products WHERE parent=? AND active=1 AND pieces>? AND pieces % ?=0 ORDER BY pieces",parent,denominator,denominator);
  }
  int cutFactor(String source,String target)throws Exception{
    var targets=cutTargets(source);var chosen=targets.stream().filter(p->p.get("id").equals(target)).findFirst();require(chosen.isPresent(),"Так разрезать товар нельзя.");
    return denominator(chosen.get())/denominator(product(source));
  }
  void cut(long actor,String source,String target,int q)throws Exception{
    qty(Integer.toString(q));long sid=ownShift(actor);int factor=cutFactor(source,target);
    require(stock(source)>=q,"Недостаточно товара для нарезки.");
    int total=Math.multiplyExact(q,factor);require(stock(target)+total<=1_000_000,"Превышен допустимый остаток.");
    move(sid,actor,source,"cut",-q,0,"В "+target+", по "+factor+" из каждой позиции");
    move(sid,actor,target,"cut",total,0,"Из "+source);
  }
  void syncHalfPrices()throws Exception{
    exec("UPDATE products AS h SET price=(SELECT q.price*2 FROM products q WHERE q.parent=h.parent AND q.pieces=4 AND q.active=1) WHERE h.kind='piece' AND h.pieces=2 AND h.active=1 AND EXISTS(SELECT 1 FROM products q WHERE q.parent=h.parent AND q.pieces=4 AND q.active=1)");
  }
  void setPrice(String id,long price)throws Exception{
    var p=product(id);require(n(p.get("active"))==1,"Позиция удалена из ассортимента.");require(price>0&&price<=100_000_000,"Некорректная цена.");
    require(!(p.get("kind").equals("piece")&&n(p.get("pieces"))==2&&scalar("SELECT COUNT(*) FROM products WHERE parent=? AND pieces=4 AND active=1",p.get("parent"))>0),"Половина стоит как две четверти. Измените цену четверти этого пирога.");
    require(!(n(p.get("pieces"))==4&&price>50_000_000),"Цена половины превысит допустимый предел.");
    exec("UPDATE products SET price=? WHERE id=?",price,id);syncHalfPrices();
  }
  List<Map<String,Object>> activeProducts()throws Exception{return rows("SELECT p.*,s.qty FROM products p JOIN stock s ON s.product=p.id WHERE p.active=1 ORDER BY p.name,p.kind,p.pieces");}
  List<Map<String,Object>> family(String id)throws Exception{
    var p=product(id);String root=p.get("parent")==null?id:p.get("parent").toString();
    return rows("SELECT p.*,s.qty FROM products p JOIN stock s ON s.product=p.id WHERE p.id=? OR p.parent=? ORDER BY p.kind,p.pieces",root,root);
  }
  void audit(long actor,String action,String id,Object before,Object after)throws Exception{
    var cashier=one("SELECT c.name FROM cashier_sessions a JOIN cashiers c ON c.id=a.cashier WHERE a.actor=?",actor);
    exec("INSERT INTO product_changes(actor,cashier,action,product,old_value,new_value,created) VALUES(?,?,?,?,?,?,?)",actor,cashier==null?null:cashier.get("name"),action,id,Json.stringify(before),Json.stringify(after),now());
  }
  void changePrice(long actor,String id,long price)throws Exception{var before=family(id);setPrice(id,price);audit(actor,"price",id,before,family(id));}
  void catalogEditable()throws Exception{
    for(var r:rows("SELECT value FROM sessions")){
      var state=(Map<?,?>)Json.parse(r.get("value").toString());Object step=state.get("step");
      require(!"count".equals(step)&&!"close_reason".equals(step)&&!("confirm".equals(step)&&"close".equals(state.get("action"))),"Сейчас идёт пересчёт при закрытии смены. Завершите его или нажмите «Отмена» у кассира.");
    }
  }
  static String normalizedName(String name){return name.strip().replaceAll("\\s+"," ").toLowerCase(Locale.ROOT).replace('ё','е');}
  void checkNewName(String name)throws Exception{
    require(!name.isBlank()&&name.length()<=80&&name.codePoints().noneMatch(Character::isISOControl),"Название: от 1 до 80 символов, без переводов строк.");
    for(var p:activeProducts())require(!normalizedName(p.get("name").toString()).equals(normalizedName(name)),"Такое название уже есть в ассортименте. Измените цену существующей позиции.");
  }
  void addProduct(long actor,String id,String name,String kind,long price,Long quarter)throws Exception{
    catalogEditable();checkNewName(name);require(id.matches("[a-z0-9_-]{1,22}")&&one("SELECT id FROM products WHERE id=?",id)==null,"Не удалось создать позицию. Начните добавление заново.");
    require(Set.of("whole","small").contains(kind),"Выберите пирог или мелкую выпечку.");require(price>0&&price<=100_000_000,"Некорректная цена.");require(quarter==null||quarter>0&&quarter<=50_000_000,"Некорректная цена четверти.");
    exec("INSERT INTO products(id,name,kind,price,active) VALUES(?,?,?,?,1)",id,name.strip(),kind,price);exec("INSERT INTO stock(product,qty) VALUES(?,0)",id);
    if(kind.equals("whole"))for(int parts:List.of(2,4)){
      String partId=id+(parts==2?"_half":"_quarter");Long partPrice=quarter==null?null:quarter*(parts==2?2:1);
      exec("INSERT INTO products(id,name,kind,price,parent,pieces,active) VALUES(?,?,'piece',?,?,?,1)",partId,name.strip(),partPrice,id,parts);exec("INSERT INTO stock(product,qty) VALUES(?,0)",partId);
    }
    audit(actor,"add",id,null,family(id));
  }
  void archiveProduct(long actor,String id)throws Exception{
    catalogEditable();var p=product(id);require(n(p.get("active"))==1,"Позиция уже удалена.");require(!p.get("kind").equals("piece"),"Удаляйте пирог целиком: целый, половина и четверть вместе.");
    var before=family(id);for(var member:before)require(scalar("SELECT COUNT(*) FROM deliveries WHERE product=? AND accepted_shift IS NULL",member.get("id"))==0,"Для этой позиции есть непринятая поставка. Сначала примите её.");
    exec("UPDATE products SET active=0 WHERE id=? OR parent=?",id,id);audit(actor,"archive",id,before,family(id));
  }
  void send(long actor,String id,int q)throws Exception{qty(Integer.toString(q));require(n(product(id).get("active"))==1,"Позиция удалена из ассортимента.");exec("INSERT INTO deliveries(product,qty,sender,created) VALUES(?,?,?,?)",id,q,actor,now());}
  void accept(long actor,long id)throws Exception{
    long sid=ownShift(actor);var d=one("SELECT * FROM deliveries WHERE id=? AND accepted_shift IS NULL",id);require(d!=null,"Поставка уже принята или не найдена.");
    move(sid,actor,d.get("product").toString(),"receipt",(int)n(d.get("qty")),0,"Поставка №"+id);
    exec("UPDATE deliveries SET accepted_shift=? WHERE id=?",sid,id);
  }
  List<Map<String,Object>> inventory()throws Exception{return rows("SELECT p.*,s.qty FROM products p JOIN stock s ON s.product=p.id WHERE p.active=1 OR s.qty>0 OR EXISTS(SELECT 1 FROM counts c JOIN shifts sh ON sh.id=c.shift WHERE c.product=p.id AND sh.closed IS NULL) ORDER BY p.name,p.kind,p.pieces");}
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
    for(var p:rows("SELECT c.*,p.name,p.kind,p.pieces FROM counts c JOIN products p ON p.id=c.product WHERE shift=? ORDER BY p.name,p.kind,p.pieces",sid)){
      String id=p.get("product").toString();b.append("\n").append(label(p)).append(": начало ").append(p.get("opening"));
      for(var m:rows("SELECT kind,SUM(delta) AS qty FROM moves WHERE shift=? AND product=? GROUP BY kind",sid,id))b.append("; ").append(kind(m.get("kind").toString())).append(" ").append(m.get("qty"));
      b.append("; расчёт ").append(p.get("expected")==null?stock(id):p.get("expected"));
      if(p.get("actual")!=null)b.append("; факт ").append(p.get("actual")).append("; разница ").append(n(p.get("actual"))-n(p.get("expected")));
    }
    for(var m:rows("SELECT p.name,m.kind,m.delta,m.comment FROM moves m JOIN products p ON p.id=m.product WHERE m.shift=? AND m.kind IN ('writeoff','adjust') ORDER BY m.id",sid))b.append("\n").append(kind(m.get("kind").toString())).append(": ").append(m.get("name")).append(" ").append(m.get("delta")).append(" — ").append(m.get("comment"));
    if(s.get("comment")!=null)b.append("\nКомментарий: ").append(s.get("comment"));return b.toString();
  }
  static String kind(String k){return switch(k){case "sale"->"продажи";case "receipt"->"приход";case "cut"->"нарезка";case "writeoff"->"списание";case "adjust"->"корректировка";default->k;};}
  static String label(Map<String,Object> p){return p.get("name")+switch(p.get("kind").toString()){case "whole"->" · целый";case "piece"->switch((int)n(p.get("pieces"))){case 2->" · половина";case 4->" · четверть";default->" · 1/"+p.get("pieces");};default->" · штука";};}
  @SuppressWarnings("unchecked") void catalog(Path path)throws Exception{
    var list=(List<Object>)Json.parse(Files.readString(path));require(!list.isEmpty(),"Каталог не должен быть пустым.");var ids=new HashSet<String>();
    for(Object o:list){var p=(Map<String,Object>)o;String id=p.get("id").toString(),name=p.get("name").toString(),kind=p.get("kind").toString();
      require(id.matches("[a-z0-9_-]{1,30}")&&ids.add(id),"Неверный или повторный id: "+id);require(!name.isBlank()&&name.length()<=80,"Название: 1–80 символов.");require(Set.of("whole","piece","small").contains(kind),"Неизвестный вид товара.");
      String parent=(String)p.get("parent");int pieces=(int)n(p.get("pieces"));
      if(kind.equals("piece")){require(parent!=null&&!parent.equals(id)&&pieces>=2&&pieces<=100,"У части нужны parent и pieces (2–100).");require(ids.contains(parent),"Целый пирог должен идти раньше частей в каталоге.");var par=product(parent);require(par.get("kind").equals("whole"),"Родитель части должен быть целым пирогом.");}
      else require(parent==null,"parent допустим только у кусочка.");
      var old=one("SELECT * FROM products WHERE id=?",id);if(old!=null)require(old.get("kind").equals(kind)&&Objects.equals(old.get("parent"),parent)&&n(old.get("pieces"))==pieces,"После создания нельзя менять тип/нарезку товара: создайте новый id.");
      Long price=p.get("price")==null?null:money(p.get("price").toString());
      exec("INSERT INTO products(id,name,kind,price,parent,pieces) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,price=excluded.price,active=1",id,name,kind,price,parent,pieces);
      exec("INSERT OR IGNORE INTO stock(product,qty) VALUES(?,0)",id);
    }
    for(var p:rows("SELECT id FROM products"))if(!ids.contains(p.get("id").toString()))exec("UPDATE products SET active=0 WHERE id=?",p.get("id"));
    require(scalar("SELECT COUNT(*) FROM (SELECT parent,pieces FROM products WHERE kind='piece' AND active=1 GROUP BY parent,pieces HAVING COUNT(*)>1)")==0,"Повторная позиция нарезки для одного пирога.");
    syncHalfPrices();
  }
  @Override public void close()throws SQLException{db.close();}
}
