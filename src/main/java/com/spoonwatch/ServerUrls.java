package com.spoonwatch;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
public final class ServerUrls {
 private ServerUrls() {}
 public static String normalizeBase(String configured) {
  if (configured == null || configured.trim().isEmpty()) throw new IllegalArgumentException("Server URL is required");
  final URI u; try { u=new URI(configured.trim()); } catch(URISyntaxException e){throw new IllegalArgumentException("Invalid server URL",e);}
  String s=u.getScheme()==null?"":u.getScheme().toLowerCase(Locale.ROOT);
  if(!s.equals("http")&&!s.equals("https")) throw new IllegalArgumentException("Server URL must use HTTP or HTTPS");
  if(u.getHost()==null||u.getRawUserInfo()!=null||u.getRawFragment()!=null||u.getRawQuery()!=null) throw new IllegalArgumentException("Server URL cannot contain credentials, query parameters, or fragments");
  String h=u.getHost().toLowerCase(Locale.ROOT); boolean local=h.equals("localhost")||h.equals("127.0.0.1")||h.equals("::1");
  if(s.equals("http")&&!local) throw new IllegalArgumentException("HTTPS is required except for loopback hosts");
  String p=u.getPath()==null?"":u.getPath().replaceAll("/+$","");
  if(p.equalsIgnoreCase("/events"))p="";
  if(!p.isEmpty())throw new IllegalArgumentException("Server URL must be a base URL or end in /events");
  try{return new URI(s,null,h,u.getPort(),"",null,null).toString().replaceAll("/$","");}catch(URISyntaxException e){throw new IllegalArgumentException("Invalid server URL",e);}
 }
 public static String events(String u){return normalizeBase(u)+"/events";}
 public static String leaderboard(String u){return normalizeBase(u)+"/leaderboard";}
 public static String feed(String u){return normalizeBase(u)+"/feed";}
}
