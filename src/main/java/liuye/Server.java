package liuye;

import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.regex.*;

public final class Server {
  private static final int MAX_BYTES = 160 * 1024 * 1024;
  private static final ObjectMapper json = new ObjectMapper();
  private static final Pattern ASSET = Pattern.compile("^data:([\\w.+/-]+);base64,([A-Za-z0-9+/=]*)$");
  private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");
  private static final Pattern LOCAL_LINK = Pattern.compile("(\\]\\(/)(note|asset)/([A-Za-z0-9_-]+)");
  private final Connection db;
  private final int webPort;
  private final int port;

  private Server(String path, int port, int webPort) throws Exception {
    this.port = port;
    this.webPort = webPort;
    if (!path.equals(":memory:")) Files.createDirectories(Path.of(path).toAbsolutePath().getParent());
    db = DriverManager.getConnection("jdbc:sqlite:" + path);
    try (Statement s = db.createStatement()) {
      s.execute("PRAGMA journal_mode=WAL");
      s.execute("PRAGMA synchronous=FULL");
      s.execute("PRAGMA busy_timeout=5000");
      s.execute("CREATE TABLE IF NOT EXISTS metadata(id INTEGER PRIMARY KEY CHECK(id=1), revision INTEGER NOT NULL)");
      s.execute("INSERT OR IGNORE INTO metadata VALUES(1,0)");
      s.execute("CREATE TABLE IF NOT EXISTS pages(id TEXT UNIQUE NOT NULL, title TEXT NOT NULL, parent TEXT, md TEXT NOT NULL, updated INTEGER NOT NULL, favorite INTEGER NOT NULL DEFAULT 0)");
      s.execute("CREATE TABLE IF NOT EXISTS assets(id TEXT UNIQUE NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL, bytes BLOB NOT NULL)");
      s.execute("CREATE TABLE IF NOT EXISTS migrations(client TEXT PRIMARY KEY)");
      boolean hasFavorite=false;
      try(var columns=s.executeQuery("PRAGMA table_info(pages)")){
        while(columns.next()) if("favorite".equals(columns.getString("name")))hasFavorite=true;
      }
      if(!hasFavorite)s.execute("ALTER TABLE pages ADD COLUMN favorite INTEGER NOT NULL DEFAULT 0");
    }
  }

  public static void main(String[] args) throws Exception {
    json.getFactory().setStreamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_BYTES).build());
    int port = Integer.parseInt(System.getenv().getOrDefault("LIUYE_API_PORT","5174"));
    int webPort = Integer.parseInt(System.getenv().getOrDefault("LIUYE_WEB_PORT","5173"));
    String path = System.getenv().getOrDefault("LIUYE_DB_PATH", "data/liuye.sqlite");
    var app = new Server(path, port, webPort);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 32);
    server.createContext("/api/",app::handle);
    server.start();
    Runtime.getRuntime().addShutdownHook(new Thread(() -> {
      server.stop(1);
      synchronized (app) {try {app.db.close();}catch(SQLException ignored){}}
    }));
    System.out.println("[留页 Java API] 127.0.0.1:"+port+" | SQLite: "+path);
  }

  private record Page(String id,String title,String parent,String md,long updated,boolean favorite) {}
  private record Asset(String id,String name,String mime,byte[] bytes) {}
  private static final class ApiError extends RuntimeException {
    final int status; ApiError(int status,String message){super(message);this.status=status;}
  }
  private static ApiError bad(String message){return new ApiError(400,message);}
  private void handle(HttpExchange ex) throws IOException {
    try {
      String host = ex.getRequestHeaders().getFirst("Host");
      if (!Set.of("127.0.0.1:"+webPort, "localhost:"+webPort, "127.0.0.1:"+port).contains(Objects.toString(host,"")))
        throw new ApiError(403,"只允许本机访问");
      String origin = ex.getRequestHeaders().getFirst("Origin");
      if(origin!=null&&!Set.of("http://127.0.0.1:"+webPort,"http://localhost:"+webPort).contains(origin))
        throw new ApiError(403,"不允许跨站访问");
      if ("cross-site".equals(ex.getRequestHeaders().getFirst("Sec-Fetch-Site"))) throw new ApiError(403,"不允许跨站访问");
      String route = ex.getRequestURI().getPath(), method = ex.getRequestMethod();
      if (route.equals("/api/health") && method.equals("GET")) { respond(ex,200,Map.of("service","liuye-java"));return; }
      if (route.equals("/api/book") && method.equals("GET")) { respond(ex,200,load(ex.getRequestURI().getQuery()));return; }
      if (route.equals("/api/book") && method.equals("PATCH")) { respond(ex,200,save(readBody(ex)));return; }
      if (route.equals("/api/migrate") && method.equals("POST")) { respond(ex,200,migrate(readBody(ex)));return; }
      throw new ApiError(404,"接口不存在");
    } catch (ApiError e) { respond(ex,e.status,Map.of("error",e.getMessage())); }
      catch (com.fasterxml.jackson.core.JacksonException e) { respond(ex,400,Map.of("error","JSON 格式错误")); }
      catch (Exception e) { e.printStackTrace();respond(ex,500,Map.of("error","SQLite 操作失败，请查看后端日志")); }
    finally { ex.close(); }
  }
  private static void respond(HttpExchange ex,int status,Object value)throws IOException {
    byte[] bytes = json.writeValueAsBytes(value);
    ex.getResponseHeaders().set("Content-Type","application/json; charset=utf-8");
    ex.getResponseHeaders().set("Cache-Control","no-store");
    ex.getResponseHeaders().set("X-Content-Type-Options","nosniff");
    ex.sendResponseHeaders(status,bytes.length);
    ex.getResponseBody().write(bytes);
  }
  private static JsonNode readBody(HttpExchange ex)throws IOException {
    String type = ex.getRequestHeaders().getFirst("Content-Type");
    if(type==null||!type.split(";")[0].trim().equalsIgnoreCase("application/json"))
      throw new ApiError(415,"需要 application/json");
    try(var in=ex.getRequestBody();var out=new ByteArrayOutputStream()) {
      byte[] buffer = new byte[16384]; int n;
      while((n=in.read(buffer))!=-1){
        if(out.size()+n>MAX_BYTES)throw new ApiError(413,"单次保存或迁移数据超过 160 MB");
        out.write(buffer,0,n);
      }
      JsonNode body=json.readTree(out.toByteArray());
      if(body==null||!body.isObject())throw bad("数据格式错误");
      return body;
    }
  }
  private static String string(JsonNode n,String key) {
    var v=n.path(key);if(!v.isTextual())throw bad("字段无效："+key);return v.textValue();
  }
  private static String id(String v){if(!ID.matcher(v).matches())throw bad("数据 ID 无效");return v;}
  private static ArrayNode array(JsonNode n,String key){
    if(!(n.path(key) instanceof ArrayNode a))throw bad("字段无效："+key);return a;
  }
  private static Page page(JsonNode n){
    String parent=n.path("parent").isNull()?null:id(string(n,"parent"));
    if(!n.path("updated").isIntegralNumber()||!n.path("updated").canConvertToLong())throw bad("修改时间无效");
    return new Page(id(string(n,"id")),string(n,"title"),parent,string(n,"md"),n.get("updated").longValue(),n.path("favorite").asBoolean(false));
  }
  private static Asset asset(JsonNode n){
    var m=ASSET.matcher(string(n,"data"));if(!m.matches())throw bad("附件格式无效");
    byte[] bytes;try{bytes=Base64.getDecoder().decode(m.group(2));}catch(IllegalArgumentException e){throw bad("附件 Base64 无效");}
    return new Asset(id(string(n,"id")),string(n,"name"),m.group(1),bytes);
  }
  private long revision()throws SQLException{
    try(var s=db.createStatement();var r=s.executeQuery("SELECT revision FROM metadata WHERE id=1")){return r.getLong(1);}
  }
  private void bump()throws SQLException{try(var s=db.createStatement()){s.executeUpdate("UPDATE metadata SET revision=revision+1 WHERE id=1");}}
  private synchronized ObjectNode load(String query)throws SQLException{
    ObjectNode result=snapshot(0,0);
    if(query!=null&&query.startsWith("client=")){
      String client=id(query.substring(7));
      try(var s=db.prepareStatement("SELECT 1 FROM migrations WHERE client=?")){
        s.setString(1,client);try(var r=s.executeQuery()){result.put("legacyMigrated",r.next());}
      }
    }
    return result;
  }
  private synchronized ObjectNode snapshot(int pages,int assets)throws SQLException {
    ObjectNode out=json.createObjectNode().put("revision",revision());
    if(pages+assets>0)out.putObject("migrated").put("pages",pages).put("assets",assets);
    if(out.get("revision").longValue()==0){out.putNull("book");return out;}
    var book=out.putObject("book");
    var ps=book.putArray("pages");
    try(var s=db.createStatement();var r=s.executeQuery("SELECT * FROM pages ORDER BY rowid")){
      while(r.next())ps.addObject().put("id",r.getString("id")).put("title",r.getString("title")).put("parent",r.getString("parent")).put("md",r.getString("md")).put("updated",r.getLong("updated")).put("favorite",r.getBoolean("favorite"));
    }
    var as=book.putArray("assets");
    try(var s=db.createStatement();var r=s.executeQuery("SELECT * FROM assets ORDER BY rowid")){
      while(r.next())as.addObject().put("id",r.getString("id")).put("name",r.getString("name")).put("data","data:"+r.getString("mime")+";base64,"+Base64.getEncoder().encodeToString(r.getBytes("bytes")));
    }
    return out;
  }
  private void putPage(Page p)throws SQLException{
    try(var s=db.prepareStatement("INSERT INTO pages(id,title,parent,md,updated,favorite) VALUES(?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET title=excluded.title,parent=excluded.parent,md=excluded.md,updated=excluded.updated,favorite=excluded.favorite")){
      s.setString(1,p.id);s.setString(2,p.title);s.setString(3,p.parent);s.setString(4,p.md);s.setLong(5,p.updated);s.setBoolean(6,p.favorite);s.executeUpdate();
    }
  }
  private void putAsset(Asset a)throws SQLException{
    try(var s=db.prepareStatement("INSERT INTO assets(id,name,mime,bytes) VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET name=excluded.name,mime=excluded.mime,bytes=excluded.bytes")){
      s.setString(1,a.id);s.setString(2,a.name);s.setString(3,a.mime);s.setBytes(4,a.bytes);s.executeUpdate();
    }
  }
  private void remove(String table,ArrayNode items)throws SQLException{
    try(var s=db.prepareStatement("DELETE FROM "+table+" WHERE id=?")){
      for(JsonNode v:items){if(!v.isTextual())throw bad("删除 ID 无效");s.setString(1,id(v.textValue()));s.addBatch();}
      s.executeBatch();
    }
  }
  private void validateTree()throws SQLException{
    Map<String,String> tree=new HashMap<>();
    try(var s=db.createStatement();var r=s.executeQuery("SELECT id,parent FROM pages")){while(r.next())tree.put(r.getString(1),r.getString(2));}
    Set<String> done=new HashSet<>();
    for(String node:tree.keySet()){
      Set<String> chain=new HashSet<>();
      while(node!=null&&!done.contains(node)){
        if(!tree.containsKey(node)||!chain.add(node))throw bad("页面层级无效");
        node=tree.get(node);
      }
      done.addAll(chain);
    }
  }
  private synchronized ObjectNode save(JsonNode n)throws Exception{
    var expected=n.path("revision");
    if(!expected.isIntegralNumber()||!expected.canConvertToLong())throw bad("保存版本无效");
    db.setAutoCommit(false);
    try{
      if (revision()!=expected.longValue())throw new ApiError(409,"另一个窗口已保存新版本；请先导出本页备份，再刷新");
      remove("pages",array(n,"removedPages"));
      remove("assets",array(n,"removedAssets"));
      for(JsonNode v:array(n,"pages"))putPage(page(v));
      for(JsonNode v:array(n,"assets"))putAsset(asset(v));
      validateTree();bump();
      long next=revision();db.commit();
      return json.createObjectNode().put("revision",next);
    }catch(Exception e){db.rollback();throw e;}finally{db.setAutoCommit(true);}
  }
  private Set<String> ids(String table)throws SQLException {
    Set<String> result=new HashSet<>();
    try(var s=db.createStatement();var r=s.executeQuery("SELECT id FROM "+table)){while(r.next())result.add(r.getString(1));}
    return result;
  }
  private static String allocate(String original,Set<String> used,Map<String,String> mapping){
    if(mapping.containsKey(original))throw bad("迁移数据包含重复 ID");
    String next=original;
    while(!used.add(next))next=UUID.randomUUID().toString();
    mapping.put(original,next);return next;
  }
  private synchronized ObjectNode migrate(JsonNode n)throws Exception {
    String client=id(string(n,"client"));
    db.setAutoCommit(false);
    int pc=0,ac=0;
    try {
      boolean already;
      try(var s=db.prepareStatement("SELECT 1 FROM migrations WHERE client=?")){s.setString(1,client);try(var r=s.executeQuery()){already=r.next();}}
      if(!already){
        var book=n.path("book");
        List<Page> ps=new ArrayList<>();
        Map<String,String> pids=new HashMap<>(), aids=new HashMap<>();
        Set<String> usedPages=ids("pages"),usedAssets=ids("assets");
        for(JsonNode v:array(book,"pages")){Page p=page(v);allocate(p.id,usedPages,pids);ps.add(p);}
        for(JsonNode v:array(book,"assets")){
          Asset a=asset(v);String next=allocate(a.id,usedAssets,aids);
          putAsset(new Asset(next,a.name,a.mime,a.bytes));ac++;
        }
        for(Page p:ps){
          Matcher m=LOCAL_LINK.matcher(p.md);
          String md=m.replaceAll(match->{
            String kind=match.group(2),old=match.group(3);
            String next=(kind.equals("note")?pids:aids).getOrDefault(old,old);
            return Matcher.quoteReplacement(match.group(1)+kind+"/"+next);
          });
          putPage(new Page(pids.get(p.id),p.title,pids.get(p.parent),md,p.updated,p.favorite));pc++;
        }
        validateTree();
        try(var s=db.prepareStatement("INSERT INTO migrations(client) VALUES(?)")){s.setString(1,client);s.executeUpdate();}
        if(pc+ac>0)bump();
      }
      db.commit();
    }catch(Exception e){db.rollback();throw e;}finally{db.setAutoCommit(true);}
    return snapshot(pc,ac);
  }
}
