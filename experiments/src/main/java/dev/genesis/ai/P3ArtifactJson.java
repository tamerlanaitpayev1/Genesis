package dev.genesis.ai;

import java.util.*;

/** Bounded artifact reader only. It does not decide policies, rewards, cohorts or qualification. */
final class P3ArtifactJson {
    private final String text;private int at,nodes;
    private P3ArtifactJson(String text){if(text.length()>2*1024*1024)throw new IllegalArgumentException("JSON character bound");this.text=text;}
    static Object parse(String text){var p=new P3ArtifactJson(text);Object value=p.value(0);p.space();if(p.at!=text.length())throw p.bad("Trailing JSON");return value;}
    private Object value(int depth) {
        if(depth>48||++nodes>100000)throw bad("JSON structure bound");space();if(at>=text.length())throw bad("Missing value");char c=text.charAt(at);
        if(c=='{'){at++;var map=new LinkedHashMap<String,Object>();space();if(take('}'))return map;
            while(true){space();if(at>=text.length()||text.charAt(at)!='"')throw bad("Object key required");String key=string();space();need(':');
                if(map.containsKey(key))throw bad("Duplicate JSON key");map.put(key,value(depth+1));space();if(take('}'))return map;need(',');}}
        if(c=='['){at++;var list=new ArrayList<Object>();space();if(take(']'))return list;while(true){list.add(value(depth+1));space();if(take(']'))return list;need(',');}}
        if(c=='"')return string();if(text.startsWith("true",at)){at+=4;return true;}if(text.startsWith("false",at)){at+=5;return false;}if(text.startsWith("null",at)){at+=4;return null;}
        int begin=at;if(take('-')&&at==text.length())throw bad("Missing number");
        if(take('0')){if(at<text.length()&&digit(text.charAt(at)))throw bad("Leading zero");}
        else {if(at>=text.length()||text.charAt(at)<'1'||text.charAt(at)>'9')throw bad("Invalid value");while(at<text.length()&&digit(text.charAt(at)))at++;}
        boolean floating=false;if(take('.')){floating=true;digits();}
        if(at<text.length()&&(text.charAt(at)=='e'||text.charAt(at)=='E')){floating=true;at++;if(at<text.length()&&(text.charAt(at)=='+'||text.charAt(at)=='-'))at++;digits();}
        String raw=text.substring(begin,at);try{if(!floating)return Long.valueOf(raw);double number=Double.parseDouble(raw);if(!Double.isFinite(number))throw bad("Nonfinite number");return number;}
        catch(NumberFormatException error){throw bad("Number out of range");}
    }
    private String string(){need('"');var out=new StringBuilder();while(at<text.length()){char c=text.charAt(at++);if(c=='"')return out.toString();if(c<32)throw bad("Control in string");
        if(c!='\\'){out.append(c);continue;}if(at>=text.length())throw bad("Incomplete escape");char escape=text.charAt(at++);
        switch(escape){case '"','\\','/'->out.append(escape);case 'b'->out.append('\b');case 'f'->out.append('\f');case 'n'->out.append('\n');case 'r'->out.append('\r');case 't'->out.append('\t');
            case 'u'->{if(at+4>text.length())throw bad("Short unicode escape");int code=0;for(int i=0;i<4;i++){int digit=Character.digit(text.charAt(at++),16);if(digit<0)throw bad("Bad unicode escape");code=code*16+digit;}out.append((char)code);}
            default->throw bad("Unknown escape");}}
        throw bad("Unterminated string");}
    private void digits(){int start=at;while(at<text.length()&&digit(text.charAt(at)))at++;if(at==start)throw bad("Digits required");}
    private static boolean digit(char c){return c>='0'&&c<='9';}
    private boolean take(char c){if(at<text.length()&&text.charAt(at)==c){at++;return true;}return false;}
    private void need(char c){if(!take(c))throw bad("Expected "+c);}
    private void space(){while(at<text.length()&&" \t\r\n".indexOf(text.charAt(at))>=0)at++;}
    private IllegalArgumentException bad(String why){return new IllegalArgumentException(why+" at character "+at);}
    @SuppressWarnings("unchecked") static Map<String,Object> object(Object value){if(!(value instanceof Map<?,?>))throw new IllegalArgumentException("JSON object required");return(Map<String,Object>)value;}
    static String string(Map<String,Object> map,String key){if(!(map.get(key) instanceof String value))throw new IllegalArgumentException("String field "+key);return value;}
    static double number(Map<String,Object> map,String key){if(!(map.get(key) instanceof Number value)||!Double.isFinite(value.doubleValue()))throw new IllegalArgumentException("Finite number "+key);return value.doubleValue();}
    static long integer(Map<String,Object> map,String key){Object value=map.get(key);if(!(value instanceof Long n))throw new IllegalArgumentException("Integer field "+key);return n;}
    static void require(boolean condition,String why){if(!condition)throw new IllegalStateException(why);}
}
