import java.util.*;
import java.nio.file.*;

/** Durable dialogs and outbox: Telegram retries never repeat a stock mutation. */
final class Bot {
  final Store s;final Set<Long> admins;final Path catalog;
  Bot(Store s,Set<Long> admins,Path catalog){this.s=s;this.admins=Set.copyOf(admins);this.catalog=catalog;}
  static final List<List<String>> MENU=List.of(List.of("Продать","Остатки"),List.of("Открыть смену","Закрыть смену"),List.of("Поставки","Нарезать пирог"),List.of("Списать","Отчёт"),List.of("Отправить товар","Каталог"),List.of("Товары и цены"),List.of("Сменить пользователя","Отмена"));
  record Reply(String text,List<List<Map<String,String>>> buttons){}
  static Reply plain(String t){return new Reply(t,null);}
  static Map<String,String> button(String text,String data){return Map.of("text",text,"callback_data",data);}
  @SuppressWarnings("unchecked") static Map<String,Object> obj(Object o){return (Map<String,Object>)o;}
  @SuppressWarnings("unchecked") Map<String,Object> session(long actor)throws Exception{var row=s.one("SELECT value FROM sessions WHERE actor=?",actor);return row==null?new LinkedHashMap<>():obj(Json.parse(row.get("value").toString()));}
  void save(long actor,Map<String,Object> state)throws Exception{s.exec("INSERT INTO sessions(actor,value) VALUES(?,?) ON CONFLICT(actor) DO UPDATE SET value=excluded.value",actor,Json.stringify(state));}
  Map<String,Object> state(String step){var m=new LinkedHashMap<String,Object>();m.put("step",step);m.put("token",UUID.randomUUID().toString().substring(0,8));return m;}
  String cb(Map<String,Object> state,String action){return state.get("token")+":"+action;}
  void queue(long chat,Reply r)throws Exception{
    // Keep reports below Telegram's per-message limit, including long product names.
    String text=r.text();while(text.length()>3500){int end=text.lastIndexOf('\n',3500);if(end<1)end=3500;enqueue(chat,text.substring(0,end),null);text=text.substring(end);}
    enqueue(chat,text,r.buttons());
  }
  void enqueue(long chat,String text,List<List<Map<String,String>>> buttons)throws Exception{
    Object markup=buttons==null?Map.of("keyboard",MENU.stream().map(row->row.stream().map(t->Map.of("text",t)).toList()).toList(),"resize_keyboard",true):Map.of("inline_keyboard",buttons);
    s.exec("INSERT INTO outbox(chat,payload) VALUES(?,?)",chat,Json.stringify(Map.of("chat_id",chat,"text",text,"reply_markup",markup)));
  }
  void handle(Map<String,Object> update)throws Exception{
    long uid=Store.n(update.get("update_id"));if(s.scalar("SELECT COUNT(*) FROM processed WHERE id=?",uid)>0)return;
    Map<String,Object> callback=update.containsKey("callback_query")?obj(update.get("callback_query")):null;
    Map<String,Object> msg=callback==null?(update.containsKey("message")?obj(update.get("message")):null):obj(callback.get("message"));
    if(msg==null){s.tx(()->{s.exec("INSERT OR IGNORE INTO processed VALUES(?)",uid);return null;});return;}
    var chat=obj(msg.get("chat"));long chatId=Store.n(chat.get("id"));var from=obj(callback==null?msg.get("from"):callback.get("from"));long actor=Store.n(from.get("id"));
    String input=Objects.toString(callback==null?msg.get("text"):callback.get("data"),"").trim();
    try{s.tx(()->{
      if(!"private".equals(chat.get("type"))) {s.exec("INSERT INTO processed VALUES(?)",uid);return null;}
      Reply reply;
      if(input.equals("/id"))reply=plain("Ваш Telegram ID: "+actor);
      else reply=entry(actor,input,callback!=null);
      s.exec("INSERT INTO processed VALUES(?)",uid);queue(chatId,reply);return null;
    });}catch(IllegalArgumentException e){s.tx(()->{s.exec("INSERT OR IGNORE INTO processed VALUES(?)",uid);queue(chatId,plain(e.getMessage()+"\nПовторите ввод или нажмите «Отмена»."));return null;});}
  }
  String cashierName(long actor)throws Exception{
    var row=s.one("SELECT c.name FROM cashier_sessions a JOIN cashiers c ON c.id=a.cashier WHERE a.actor=?",actor);
    return row==null?null:row.get("name").toString();
  }
  Reply chooseCashier(long actor)throws Exception{
    var st=state("profile");save(actor,st);var buttons=new ArrayList<List<Map<String,String>>>();
    for(String id:List.of("nastya","vlada","alena","daniil")){
      var c=s.one("SELECT name FROM cashiers WHERE id=?",id);
      buttons.add(List.of(button(c.get("name").toString(),cb(st,"user_"+id))));
    }
    return new Reply("Кто работает? Выберите пользователя:",buttons);
  }
  Reply entry(long actor,String input,boolean callback)throws Exception{
    String name=cashierName(actor);var st=session(actor);
    boolean choosing="profile".equals(st.get("step"));
    if(!callback&&(input.equals("Сменить пользователя")||input.equals("/user"))){
      var sh=s.shift();Store.require(sh==null||Store.n(sh.get("owner"))!=actor,"Сначала закройте свою смену, затем смените пользователя.");
      return chooseCashier(actor);
    }
    if(name==null||choosing){
      String id=null;
      if(callback&&choosing&&input.startsWith(Objects.toString(st.get("token"))+":user_"))id=input.substring(input.indexOf(":user_")+6);
      else if(!callback){var c=s.one("SELECT id FROM cashiers WHERE name=?",input);if(c!=null)id=c.get("id").toString();}
      if(id==null)return chooseCashier(actor);
      var c=s.one("SELECT * FROM cashiers WHERE id=?",id);Store.require(c!=null,"Выберите пользователя из списка.");
      s.exec("INSERT INTO cashier_sessions(actor,cashier) VALUES(?,?) ON CONFLICT(actor) DO UPDATE SET cashier=excluded.cashier",actor,id);
      save(actor,new LinkedHashMap<>());
      return plain("Выбран пользователь: "+c.get("name")+".\nНажмите «Открыть смену», чтобы начать работу.");
    }
    return process(actor,name,input,callback);
  }
  Reply process(long actor,String name,String input,boolean callback)throws Exception{
    var st=session(actor);String step=Objects.toString(st.get("step"),"");
    if(callback){String prefix=Objects.toString(st.get("token"),"-")+":";if(!input.startsWith(prefix))return plain("Эта кнопка устарела. Начните действие из меню.");input=input.substring(prefix.length());}
    else {
      if(input.equals("/start")||input.equals("Отмена")||input.equals("/cancel")){save(actor,new LinkedHashMap<>());return plain("Белкины пироги · "+name+"\nВыберите действие. Продажа: товар → количество → подтверждение.\n«Сменить пользователя» — выбрать другое имя; /help — справка.");}
      if(input.equals("/help"))return plain("Кассир: открыть смену, принять поставки, продавать, нарезать, списывать, закрыть с пересчётом.\nАдминистратор: отправки, /price ID ЦЕНА, /reload (products.json), /report НОМЕР.\nНаличные и карта суммируются; это товарный учёт.\n«Отмена» отменяет незавершённый ввод.");
      if(input.startsWith("/price ")){admin(actor);String[] a=input.split("\\s+");Store.require(a.length==3,"Пример: /price kurnik 850");s.changePrice(actor,a[1],Store.money(a[2]));return plain("Цена обновлена. Половина = две четверти. Старые продажи сохраняют прежнюю цену.");}
      if(input.equals("Товары и цены")||input.equals("/products")){
        admin(actor);var ns=state("manage");save(actor,ns);return new Reply("Управление ассортиментом. Выберите действие:",List.of(List.of(button("Изменить цену",cb(ns,"edit"))),List.of(button("Добавить позицию",cb(ns,"add"))),List.of(button("Удалить позицию",cb(ns,"archive")))));
      }
      if(input.equals("/reload")){admin(actor);Store.require(s.shift()==null,"Импортируйте каталог между сменами.");var ns=state("confirm");ns.put("action","reload_catalog");ns.put("fileHash",catalogHash());save(actor,ns);return confirm(ns,"Заменить ассортимент и цены содержимым products.json?\nЭто отменит ручные изменения цен и удалений для позиций из файла. Добавленные в боте товары, которых нет в файле, будут убраны из продаж. История и остатки сохранятся.\nДля обычного редактирования используйте «Товары и цены».");}
      if(input.startsWith("/report ")){String id=input.substring(8).trim();long sid=Store.qty(id);var sh=s.one("SELECT owner FROM shifts WHERE id=?",sid);Store.require(sh!=null,"Смена не найдена.");Store.require(isAdmin(actor)||Store.n(sh.get("owner"))==actor,"Доступ только к своим сменам.");return plain(s.report(sid));}
      if(input.equals("Каталог")){var b=new StringBuilder("Товары и цены (ID для /price):\n");for(var p:s.inventory())b.append(p.get("id")).append(" — ").append(Store.label(p)).append(" — ").append(p.get("price")==null?"цена не задана":Store.rub(Store.n(p.get("price")))).append("\n");return plain(b.toString());}
      if(input.equals("Остатки")){var b=new StringBuilder("Остатки торговой точки:\n");for(var p:s.inventory())b.append(Store.label(p)).append(": ").append(p.get("qty")).append("\n");return plain(b.toString());}
      if(input.equals("Отчёт")){var sh=s.shift();if(sh==null)sh=s.one("SELECT * FROM shifts ORDER BY id DESC LIMIT 1");Store.require(sh!=null,"Смен ещё нет.");Store.require(isAdmin(actor)||Store.n(sh.get("owner"))==actor,"Для своей смены: /report НОМЕР");return plain(s.report(Store.n(sh.get("id"))));}
      if(input.equals("Открыть смену")){long id=s.open(actor,name);save(actor,new LinkedHashMap<>());return plain("Смена №"+id+" открыта. Остатки перенесены с предыдущей смены. Проверьте «Остатки» и примите поставки.");}
      if(input.equals("Поставки")){s.ownShift(actor);var ns=state("delivery");save(actor,ns);var buttons=new ArrayList<List<Map<String,String>>>();for(var d:s.rows("SELECT d.*,p.name,p.kind,p.pieces FROM deliveries d JOIN products p ON p.id=d.product WHERE accepted_shift IS NULL ORDER BY d.id LIMIT 40"))buttons.add(List.of(button("№"+d.get("id")+" "+Store.label(d)+" × "+d.get("qty"),cb(ns,"d"+d.get("id")))));return buttons.isEmpty()?plain("Непринятых поставок нет."):new Reply("Выберите поставку, которую фактически получили (первые 40):",buttons);}
      if(input.equals("Закрыть смену")){s.ownShift(actor);var ns=state("count");ns.put("counts",new LinkedHashMap<String,Object>());ns.put("index",0);save(actor,ns);return countPrompt(ns);}
      String action=switch(input){case "Продать"->"sale";case "Списать"->"writeoff";case "Нарезать пирог"->"cut";case "Отправить товар"->"send";default->null;};
      if(action!=null){if(action.equals("send"))admin(actor);else s.ownShift(actor);var ns=state("select");ns.put("action",action);ns.put("page",0);save(actor,ns);return products(ns);}
    }
    Reply managed=manageFlow(actor,st,input,callback);if(managed!=null)return managed;
    if(callback&&step.equals("select")){
      if(input.startsWith("page")){int page=Integer.parseInt(input.substring(4));Store.require(page>=0,"Неверная страница.");st.put("page",page);save(actor,st);return products(st);}
      Store.require(input.startsWith("p"),"Выберите товар.");String id=input.substring(1);var p=s.product(id);
      st.put("product",id);
      if(st.get("action").equals("cut")){
        var targets=s.cutTargets(id);Store.require(!targets.isEmpty(),"Этот товар нельзя разрезать дальше.");
        if(targets.size()>1){st.put("step","cut_target");save(actor,st);var buttons=new ArrayList<List<Map<String,String>>>();for(var t:targets)buttons.add(List.of(button(Store.label(t),cb(st,"t"+t.get("id")))));return new Reply("Во что нарезать: "+Store.label(p)+"?",buttons);}
        st.put("target",targets.getFirst().get("id"));
      }
      st.put("step","qty");save(actor,st);return plain(Store.label(p)+"\nВведите количество позиций"+(st.get("action").equals("cut")?" для нарезки":"")+":");
    }
    if(callback&&step.equals("cut_target")){
      Store.require(input.startsWith("t"),"Выберите результат нарезки.");String target=input.substring(1),source=st.get("product").toString();s.cutFactor(source,target);st.put("target",target);st.put("step","qty");save(actor,st);return plain(Store.label(s.product(source))+"\nВведите количество позиций для нарезки:");
    }
    if(callback&&step.equals("delivery")){Store.require(input.startsWith("d"),"Выберите поставку.");long id=Store.qty(input.substring(1));var d=s.one("SELECT d.*,p.name,p.kind,p.pieces FROM deliveries d JOIN products p ON p.id=d.product WHERE d.id=? AND accepted_shift IS NULL",id);Store.require(d!=null,"Поставка уже принята.");var ns=state("confirm");ns.put("action","accept");ns.put("delivery",id);save(actor,ns);return confirm(ns,"Принять поставку №"+id+": "+Store.label(d)+" × "+d.get("qty")+"?");}
    if(!callback&&step.equals("qty")){st.put("qty",Store.qty(input));if(st.get("action").equals("writeoff")){st.put("step","reason");save(actor,st);return plain("Введите причину списания:");}return prepare(actor,st);}
    if(!callback&&step.equals("reason")){Store.require(!input.isBlank()&&input.length()<=1000,"Комментарий: от 1 до 1000 символов.");st.put("reason",input);return prepare(actor,st);}
    if(!callback&&step.equals("count")){
      int value;try{value=Integer.parseInt(input);}catch(NumberFormatException e){throw new IllegalArgumentException("Введите целый остаток, 0 если товара нет.");}Store.require(value>=0&&value<=1000000,"Остаток: от 0 до 1000000.");
      var inv=s.inventory();int index=(int)Store.n(st.get("index"));obj(st.get("counts")).put(inv.get(index).get("id").toString(),value);st.put("index",index+1);
      if(index+1<inv.size()){save(actor,st);return countPrompt(st);}
      st.put("step","close_reason");save(actor,st);return plain("Пересчёт завершён. Введите комментарий к закрытию (обязателен при расхождениях), либо «-» если всё совпало.");
    }
    if(!callback&&step.equals("close_reason")){
      String reason=input.equals("-")?"":input;Store.require(reason.length()<=1000,"Комментарий не длиннее 1000 символов.");st.put("reason",reason);st.put("step","confirm");st.put("action","close");st.put("token",UUID.randomUUID().toString().substring(0,8));
      var b=new StringBuilder("Закрытие смены. Расчёт → факт:\n");boolean diff=false;for(var p:s.inventory()){long a=Store.n(obj(st.get("counts")).get(p.get("id").toString()));b.append(Store.label(p)).append(": ").append(p.get("qty")).append(" → ").append(a).append("\n");if(a!=Store.n(p.get("qty")))diff=true;}
      Store.require(!diff||!reason.isBlank(),"Есть расхождения. Введите причину.");b.append("Комментарий: ").append(reason.isBlank()?"без расхождений":reason).append("\nПодтвердить закрытие?");save(actor,st);return confirm(st,b.toString());
    }
    if(callback&&step.equals("confirm")&&input.equals("yes")){
      String action=st.get("action").toString();String result;
      if(action.equals("accept")){s.accept(actor,Store.n(st.get("delivery")));result="Поставка принята. Остатки увеличены.";}
      else if(action.equals("close")){long id=s.ownShift(actor);s.close(actor,obj(st.get("counts")),Objects.toString(st.get("reason"),""));result=s.report(id);for(long admin:admins)if(admin!=actor)queue(admin,plain(result));}
      else {String id=st.get("product").toString();int q=(int)Store.n(st.get("qty"));
        switch(action){case "sale"->{var p=s.product(id);Store.require(Store.n(p.get("price"))==Store.n(st.get("price")),"Цена изменилась. Начните продажу заново.");s.sale(actor,id,q);}case "writeoff"->s.writeoff(actor,id,q,st.get("reason").toString());case "cut"->{Store.require(st.get("target")!=null,"Начните нарезку заново.");s.cut(actor,id,st.get("target").toString(),q);}case "send"->{admin(actor);s.send(actor,id,q);}default->throw new IllegalArgumentException("Неизвестная операция.");}
        result=action.equals("send")?"Отправка записана. Товар попадёт в остатки после принятия кассиром.":"Готово: "+Store.label(s.product(id))+" × "+q+". Остаток: "+s.stock(id);
      }
      save(actor,new LinkedHashMap<>());return plain(result);
    }
    return plain("Выберите действие кнопками. Для выхода из ввода нажмите «Отмена».");
  }
  boolean isAdmin(long actor){return admins.isEmpty()||admins.contains(actor);}
  void admin(long actor){Store.require(isAdmin(actor),"Действие доступно администратору.");}
  Reply manageFlow(long actor,Map<String,Object> st,String input,boolean callback)throws Exception{
    String step=Objects.toString(st.get("step"),"");String action=Objects.toString(st.get("action"),"");
    if(!(step.startsWith("manage")||step.startsWith("add_")||step.equals("edit_value")||step.equals("confirm")&&Set.of("edit_price","add_product","archive_product","reload_catalog").contains(action)))return null;
    admin(actor);
    if(callback&&step.equals("manage")){
      if(input.equals("add")){s.catalogEditable();var ns=state("add_kind");save(actor,ns);return new Reply("Что добавляем?",List.of(List.of(button("Пирог: целый, половина, четверть",cb(ns,"whole"))),List.of(button("Мелкая выпечка / товар поштучно",cb(ns,"small")))));}
      Store.require(input.equals("edit")||input.equals("archive"),"Выберите действие кнопкой.");
      if(input.equals("archive"))s.catalogEditable();
      var ns=state("manage_select");ns.put("action",input.equals("edit")?"edit_price":"archive_product");ns.put("page",0);save(actor,ns);return manageProducts(ns);
    }
    if(step.equals("manage_select")){
      if(!callback){Store.require(!input.isBlank()&&input.length()<=80,"Введите часть названия товара.");st.put("query",input);st.put("page",0);save(actor,st);return manageProducts(st);}
      if(input.startsWith("page")){int page=Integer.parseInt(input.substring(4));Store.require(page>=0,"Неверная страница.");st.put("page",page);save(actor,st);return manageProducts(st);}
      Store.require(input.startsWith("p"),"Выберите позицию.");String id=input.substring(1);var p=s.product(id);Store.require(Store.n(p.get("active"))==1,"Позиция уже удалена.");
      if(action.equals("edit_price")){
        String note="";
        if(p.get("kind").equals("piece")&&Store.n(p.get("pieces"))==2){
          var quarter=s.one("SELECT * FROM products WHERE parent=? AND pieces=4 AND active=1",p.get("parent"));
          if(quarter!=null){p=quarter;id=p.get("id").toString();note="Половина стоит как две четверти. Меняем цену четверти, половина пересчитается автоматически.\n";}
        }
        var ns=state("edit_value");ns.put("product",id);ns.put("oldPrice",p.get("price"));save(actor,ns);
        return plain(note+Store.label(p)+"\nСейчас: "+(p.get("price")==null?"цена не задана":Store.rub(Store.n(p.get("price"))))+"\nВведите новую цену в рублях:");
      }
      Store.require(!p.get("kind").equals("piece"),"Выберите целый пирог или штучный товар.");s.catalogEditable();
      var ns=state("confirm");ns.put("action","archive_product");ns.put("product",id);save(actor,ns);
      var text=new StringBuilder("Удалить из ассортимента: "+p.get("name")+"?\n");
      for(var member:s.family(id))if(Store.n(member.get("active"))==1||Store.n(member.get("qty"))>0)text.append(Store.label(member)).append(": остаток ").append(member.get("qty")).append("\n");
      text.append("Пирог удаляется вместе с половинами и четвертями. Продажи и новые отправки прекращаются. История сохраняется; остатки доступны для списания и пересчёта.");return confirm(ns,text.toString());
    }
    if(!callback&&step.equals("edit_value")){
      long value=Store.money(input);String id=st.get("product").toString();var p=s.product(id);
      var ns=state("confirm");ns.put("action","edit_price");ns.put("product",id);ns.put("oldPrice",st.get("oldPrice"));ns.put("price",value);save(actor,ns);
      return confirm(ns,"Новая цена: "+Store.label(p)+" — "+Store.rub(value)+(Store.n(p.get("pieces"))==4?"\nПоловина — "+Store.rub(value*2):"")+"\nПодтвердить?");
    }
    if(callback&&step.equals("add_kind")){
      Store.require(Set.of("whole","small").contains(input),"Выберите вид товара.");st.put("kind",input);st.put("step","add_name");save(actor,st);return plain("Введите название новой позиции:");
    }
    if(!callback&&step.equals("add_name")){
      s.checkNewName(input);st.put("name",input.strip());st.put("step","add_price");save(actor,st);return plain(st.get("kind").equals("whole")?"Введите цену целого пирога в рублях:":"Введите цену за штуку в рублях:");
    }
    if(!callback&&step.equals("add_price")){
      st.put("price",Store.money(input));if(st.get("kind").equals("whole")){st.put("step","add_quarter");save(actor,st);return plain("Введите цену четверти. Половина будет стоить как две четверти.\nЕсли продаёте только целый пирог, отправьте «-».");}return prepareNewProduct(actor,st);
    }
    if(!callback&&step.equals("add_quarter")){st.put("quarter",input.equals("-")?null:Store.money(input));return prepareNewProduct(actor,st);}
    if(callback&&step.equals("confirm")&&input.equals("yes")){
      String result;
      if(action.equals("edit_price")){
        String id=st.get("product").toString();Store.require(Store.n(s.product(id).get("price"))==Store.n(st.get("oldPrice")),"Цену уже изменили. Выберите товар заново.");
        s.changePrice(actor,id,Store.n(st.get("price")));result="Цена сохранена. Половина = две четверти. Старые продажи сохраняют прежнюю цену.";
      }else if(action.equals("reload_catalog")){
        Store.require(s.shift()==null,"Импортируйте каталог между сменами.");Store.require(catalogHash().equals(st.get("fileHash")),"Файл каталога изменился. Начните импорт заново командой /reload.");
        var before=s.activeProducts();s.catalog(catalog);s.audit(actor,"import","catalog",before,s.activeProducts());result="Каталог импортирован. История и остатки сохранены. Половина = две четверти.";
      }else if(action.equals("add_product")){
        String id=st.get("product").toString();s.addProduct(actor,id,st.get("name").toString(),st.get("kind").toString(),Store.n(st.get("price")),st.get("quarter")==null?null:Store.n(st.get("quarter")));
        result="Позиция добавлена: "+st.get("name")+". Начальный остаток — 0. Отправьте товар и примите поставку, чтобы начать продажи.";
      }else{s.archiveProduct(actor,st.get("product").toString());result="Позиция удалена из продаж. История и остатки сохранены. Остатки можно списать или пересчитать при закрытии смены.";}
      save(actor,new LinkedHashMap<>());return plain(result);
    }
    return plain("Продолжите ввод или нажмите «Отмена».");
  }
  Reply prepareNewProduct(long actor,Map<String,Object> st)throws Exception{
    st.put("step","confirm");st.put("action","add_product");st.put("product","item_"+UUID.randomUUID().toString().replace("-","").substring(0,12));st.put("token",UUID.randomUUID().toString().substring(0,8));save(actor,st);
    String parts="";if(st.get("kind").equals("whole"))parts=st.get("quarter")==null?"\nПоловина и четверть — без цены, продажа частей запрещена.":"\nПоловина: "+Store.rub(Store.n(st.get("quarter"))*2)+"\nЧетверть: "+Store.rub(Store.n(st.get("quarter")));
    return confirm(st,"Добавить: "+st.get("name")+"\n"+(st.get("kind").equals("whole")?"Целый: ":"За штуку: ")+Store.rub(Store.n(st.get("price")))+parts+"\nПодтвердить?");
  }
  String catalogHash()throws Exception{return Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(catalog)));}
  Reply manageProducts(Map<String,Object> st)throws Exception{
    boolean archive=st.get("action").equals("archive_product");String query=Store.normalizedName(Objects.toString(st.get("query"),""));
    var all=s.activeProducts().stream().filter(p->(!archive||!p.get("kind").equals("piece"))&&Store.normalizedName(p.get("name").toString()).contains(query)).toList();
    int page=(int)Store.n(st.get("page")),start=page*12;var buttons=new ArrayList<List<Map<String,String>>>();
    for(var p:all.subList(Math.min(start,all.size()),Math.min(start+12,all.size())))buttons.add(List.of(button(Store.label(p)+" · "+(p.get("price")==null?"без цены":Store.rub(Store.n(p.get("price")))),cb(st,"p"+p.get("id")))));
    var nav=new ArrayList<Map<String,String>>();if(page>0)nav.add(button("←",cb(st,"page"+(page-1))));if(start+12<all.size())nav.add(button("→",cb(st,"page"+(page+1))));if(!nav.isEmpty())buttons.add(nav);
    String text=(archive?"Какую позицию удалить?":"Какую цену изменить?")+" Страница "+(page+1)+".\nМожно отправить часть названия для поиска.";
    return buttons.isEmpty()?plain("Позиции не найдены. Введите другое название или нажмите «Отмена»."):new Reply(text,buttons);
  }
  Reply prepare(long actor,Map<String,Object> st)throws Exception{
    var p=s.product(st.get("product").toString());String action=st.get("action").toString();long q=Store.n(st.get("qty"));
    String title=switch(action){case "sale"->"Продать";case "writeoff"->"Списать";case "cut"->"Нарезать";default->"Отправить";};
    String extra="";if(action.equals("sale")){Store.require(p.get("price")!=null,"Цена не задана. Обратитесь к администратору.");st.put("price",p.get("price"));extra="\nИтого: "+Store.rub(Math.multiplyExact(q,Store.n(p.get("price"))));}
    if(action.equals("cut")){String target=st.get("target").toString();int factor=s.cutFactor(p.get("id").toString(),target);extra="\nПолучится: "+Store.label(s.product(target))+" × "+q*factor;}
    if(action.equals("writeoff"))extra="\nПричина: "+st.get("reason");
    st.put("step","confirm");st.put("token",UUID.randomUUID().toString().substring(0,8));save(actor,st);return confirm(st,title+": "+Store.label(p)+" × "+q+extra+"\nПодтвердить?");
  }
  Reply confirm(Map<String,Object> st,String text){return new Reply(text,List.of(List.of(button("Подтвердить",cb(st,"yes")))));}
  Reply countPrompt(Map<String,Object> st)throws Exception{var inv=s.inventory();int i=(int)Store.n(st.get("index"));Store.require(!inv.isEmpty(),"Каталог пуст.");var p=inv.get(i);return plain("Пересчёт "+(i+1)+"/"+inv.size()+"\n"+Store.label(p)+"\nПо учёту: "+p.get("qty")+". Введите фактическое количество (включая 0):");}
  Reply products(Map<String,Object> st)throws Exception{
    var all=new ArrayList<Map<String,Object>>();for(var p:s.inventory())if((st.get("action").equals("writeoff")||Store.n(p.get("active"))==1)&&(!st.get("action").equals("cut")||!s.cutTargets(p.get("id").toString()).isEmpty()))all.add(p);int page=(int)Store.n(st.get("page"));int start=page*12;var buttons=new ArrayList<List<Map<String,String>>>();
    for(var p:all.subList(Math.min(start,all.size()),Math.min(start+12,all.size())))buttons.add(List.of(button(Store.label(p)+" · "+p.get("qty")+" шт.",cb(st,"p"+p.get("id")))));
    var nav=new ArrayList<Map<String,String>>();if(page>0)nav.add(button("←",cb(st,"page"+(page-1))));if(start+12<all.size())nav.add(button("→",cb(st,"page"+(page+1))));if(!nav.isEmpty())buttons.add(nav);return new Reply("Выберите товар (страница "+(page+1)+"):",buttons);
  }
}
