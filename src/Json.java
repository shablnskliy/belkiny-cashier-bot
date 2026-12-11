import java.util.*;

/** Small strict JSON codec; application has no external runtime dependencies. */
final class Json {
  static Object parse(String s) { Parser p=new Parser(s); Object v=p.value(0); p.ws(); if(p.i!=s.length())throw new IllegalArgumentException("Лишние данные JSON"); return v; }
  static String stringify(Object v) { StringBuilder b=new StringBuilder(); write(b,v); return b.toString(); }
  static void write(StringBuilder b,Object v) {
    if(v==null){b.append("null");return;}
    if(v instanceof String s){b.append('"');for(char c:s.toCharArray()){switch(c){case '"'->b.append("\\\"");case '\\'->b.append("\\\\");case '\n'->b.append("\\n");case '\r'->b.append("\\r");case '\t'->b.append("\\t");default->{if(c<32)b.append(String.format("\\u%04x",(int)c));else b.append(c);}}}b.append('"');return;}
    if(v instanceof Number n){if(!Double.isFinite(n.doubleValue()))throw new IllegalArgumentException("Некорректное число"); b.append(v);return;}
    if(v instanceof Boolean){b.append(v);return;}
    if(v instanceof Map<?,?> m){b.append('{');boolean first=true;for(var e:m.entrySet()){if(!first)b.append(',');first=false;write(b,e.getKey().toString());b.append(':');write(b,e.getValue());}b.append('}');return;}
    if(v instanceof Iterable<?> a){b.append('[');boolean first=true;for(Object o:a){if(!first)b.append(',');first=false;write(b,o);}b.append(']');return;}
    throw new IllegalArgumentException("Неподдерживаемый тип JSON");
  }
  static class Parser {
    final String s; int i=0;
    Parser(String s){this.s=s;}
    void ws(){while(i<s.length()&&" \r\n\t".indexOf(s.charAt(i))>=0)i++;}
    void need(char c){ws();if(i>=s.length()||s.charAt(i++)!=c)throw new IllegalArgumentException("Некорректный JSON");}
    Object value(int depth){if(depth>100)throw new IllegalArgumentException("Слишком глубокий JSON");ws();if(i>=s.length())throw new IllegalArgumentException("Пустой JSON");char c=s.charAt(i);
      if(c=='"')return str();
      if(c=='{'){i++;Map<String,Object> m=new LinkedHashMap<>();ws();if(i<s.length()&&s.charAt(i)=='}'){i++;return m;}while(true){ws();String key=str();if(m.containsKey(key))throw new IllegalArgumentException("Повтор ключа JSON");need(':');m.put(key,value(depth+1));ws();if(i<s.length()&&s.charAt(i)=='}'){i++;return m;}need(',');}}
      if(c=='['){i++;List<Object> a=new ArrayList<>();ws();if(i<s.length()&&s.charAt(i)==']'){i++;return a;}while(true){a.add(value(depth+1));ws();if(i<s.length()&&s.charAt(i)==']'){i++;return a;}need(',');}}
      for(String word:List.of("true","false","null")){if(s.startsWith(word,i)){i+=word.length();return word.equals("null")?null:Boolean.valueOf(word);}}
      int start=i;if(c=='-')i++;if(i>=s.length())throw new IllegalArgumentException("Некорректное число");if(s.charAt(i)=='0')i++;else{if(s.charAt(i)<'1'||s.charAt(i)>'9')throw new IllegalArgumentException("Некорректное число");while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;}
      if(i<s.length()&&s.charAt(i)=='.'){i++;int x=i;while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;if(x==i)throw new IllegalArgumentException("Некорректное число");}
      if(i<s.length()&&"eE".indexOf(s.charAt(i))>=0){i++;if(i<s.length()&&"+-".indexOf(s.charAt(i))>=0)i++;int x=i;while(i<s.length()&&Character.isDigit(s.charAt(i)))i++;if(x==i)throw new IllegalArgumentException("Некорректное число");}
      double n=Double.parseDouble(s.substring(start,i));if(!Double.isFinite(n))throw new IllegalArgumentException("Слишком большое число");return n;
    }
    String str(){need('"');StringBuilder b=new StringBuilder();while(i<s.length()){char c=s.charAt(i++);if(c=='"')return b.toString();if(c<32)throw new IllegalArgumentException("Управляющий символ JSON");if(c=='\\'){if(i>=s.length())break;char e=s.charAt(i++);switch(e){case '"','\\','/'->b.append(e);case 'b'->b.append('\b');case 'f'->b.append('\f');case 'n'->b.append('\n');case 'r'->b.append('\r');case 't'->b.append('\t');case 'u'->{if(i+4>s.length())throw new IllegalArgumentException("Некорректный Unicode");b.append((char)Integer.parseInt(s.substring(i,i+4),16));i+=4;}default->throw new IllegalArgumentException("Некорректный escape");}}else b.append(c);}throw new IllegalArgumentException("Незакрытая строка JSON");}
  }
}
