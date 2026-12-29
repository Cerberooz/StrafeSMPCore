package cerberooz.cerberooz.strafeSMPCore.axir;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;

/** Bounded CPU/IO worker; no Bukkit calls or live inventory references. */
final class AxirRenderer implements AutoCloseable {
    record Scene(String key,String player,String backup,String category,String time,String skin,String container,List<AxirItems.View> items) { }
    private final ThreadPoolExecutor worker;
    private final LinkedHashMap<String,byte[]> pngs=new LinkedHashMap<>(16,.75f,true);
    private final Map<String,BufferedImage> icons=new LinkedHashMap<>(16,.75f,true),skins=new LinkedHashMap<>();
    private int bytes,iconBytes;private final int cap;private final Path overrides;
    private final HttpClient http=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ScheduledExecutorService deadlines=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"Strafe-AXIR-image-deadlines");t.setDaemon(true);return t;});
    AxirRenderer(Path overrides,int cap,int queue){this.overrides=overrides;this.cap=cap;worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(queue),r->{Thread t=new Thread(r,"Strafe-AXIR-images");t.setDaemon(true);return t;},new ThreadPoolExecutor.AbortPolicy());}
    CompletableFuture<byte[]> render(Scene scene){CompletableFuture<byte[]> result=new CompletableFuture<>();try{worker.execute(()->{try{
        byte[] cached=pngs.get(scene.key());if(cached!=null){result.complete(cached);return;}
        byte[] data=draw(scene);int weight=weight(scene.key(),data);while(bytes+weight>cap&&!pngs.isEmpty()){var it=pngs.entrySet().iterator();var old=it.next();bytes-=weight(old.getKey(),old.getValue());it.remove();}if(weight<=cap){pngs.put(scene.key(),data);bytes+=weight;}result.complete(data);
    }catch(Exception e){result.completeExceptionally(e);}});}catch(RejectedExecutionException e){result.completeExceptionally(e);}return result;}
    private BufferedImage inventoryGui,shulkerGui;
    private MinecraftFont font;
    private byte[] draw(Scene s)throws Exception{
        if(inventoryGui==null){inventoryGui=resource("gui/inventory.png");shulkerGui=resource("gui/shulker_box.png");font=new MinecraftFont(resource("gui/ascii.png"));}
        boolean root=s.container().isEmpty();int height=root?498:228;
        BufferedImage out=new BufferedImage(528,height,BufferedImage.TYPE_INT_ARGB);Graphics2D g=out.createGraphics();
        try{
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_OFF);
            BufferedImage background=root?inventoryGui:shulkerGui;
            g.drawImage(background,0,0,528,height,0,0,176,root?166:76,null);
            if(!root)g.drawImage(background,0,219,528,228,0,163,176,166,null);
            if(root){
                // Keep vanilla armor/offhand/storage/hotbar slots; replace only the crafting area.
                g.setColor(new Color(198,198,198));g.fillRect(96*3,6*3,76*3,73*3);
                font.text(g,"#"+s.backup(),98*3,8*3,0x404040,3,72);
                font.text(g,s.player(),98*3,20*3,0x404040,3,72);
                font.text(g,s.category(),98*3,32*3,0x404040,3,72);
                font.text(g,"Items: "+s.items().size(),98*3,44*3,0x404040,3,72);
                portrait(g,skin(s.skin()));
            }else font.text(g,"Shulker Box",8*3,6*3,0x404040,3,160);
            for(AxirItems.View item:s.items()){
                int n=Integer.parseInt(item.path().substring(item.path().lastIndexOf('/')+1));int x,y;
                if(!root){x=8+n%9*18;y=18+n/9*18;}
                else if(n<9){x=8+n*18;y=142;}
                else if(n<36){x=8+n%9*18;y=84+(n/9-1)*18;}
                else if(n<40){x=8;y=8+(39-n)*18;}
                else{x=77;y=62;}
                x*=3;y*=3;
                BufferedImage icon=icon(item.icon(),item.material());
                if(icon!=null)g.drawImage(icon,x,y,48,48,null);
                else{g.setColor(new Color(30,30,30));g.fillRect(x,y,48,48);g.setColor(Color.MAGENTA);g.fillRect(x,y,24,24);g.fillRect(x+24,y+24,24,24);}
                if(item.amount()>1){String count=""+item.amount();int tx=x+51-font.width(count)*3;int ty=y+30;font.text(g,count,tx+3,ty+3,0x3f3f3f,3,32);font.text(g,count,tx,ty,0xffffff,3,32);}
                if(item.excluded()){g.setColor(new Color(0,0,0,155));g.fillRect(x,y,48,48);g.setColor(new Color(240,80,80));g.setStroke(new BasicStroke(3));g.drawLine(x+3,y+3,x+45,y+45);g.drawLine(x+45,y+3,x+3,y+45);}
            }
        }finally{g.dispose();}
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();ImageIO.write(out,"png",bytes);return bytes.toByteArray();
    }
    /** Original Minecraft ASCII bitmap, drawn on an integer pixel grid rather than a system font. */
    private static final class MinecraftFont {
        private final BufferedImage atlas;private final String chars;private final int cell;private final Map<Character,Integer> widths=new HashMap<>();
        MinecraftFont(BufferedImage atlas)throws IOException{
            this.atlas=atlas;cell=atlas.getWidth()/16;
            try(InputStream input=AxirRenderer.class.getResourceAsStream("/axir/gui/font-chars.txt")){chars=new String(Objects.requireNonNull(input).readAllBytes(),java.nio.charset.StandardCharsets.UTF_8);}
            for(int n=0;n<chars.length();n++){int last=-1;for(int x=0;x<cell;x++)for(int y=0;y<cell;y++)if((atlas.getRGB(n%16*cell+x,n/16*cell+y)>>>24)!=0)last=Math.max(last,x);widths.put(chars.charAt(n),chars.charAt(n)==' '?4:last+2);}
        }
        int width(String text){int w=0;for(char c:text.toCharArray())w+=widths.getOrDefault(c,6);return w;}
        void text(Graphics2D g,String text,int x,int y,int rgb,int scale,int maxWidth){
            int used=0;g.setColor(new Color(rgb));for(char c:text.toCharArray()){
                int index=chars.indexOf(c);if(index<0)index=chars.indexOf('?');int advance=widths.getOrDefault(c,6);if(used+advance>maxWidth)break;
                if(c!=' ')for(int px=0;px<cell;px++)for(int py=0;py<cell;py++)if((atlas.getRGB(index%16*cell+px,index/16*cell+py)>>>24)!=0)g.fillRect(x+(used+px)*scale,y+py*scale,scale,scale);
                used+=advance;
            }
        }
    }
    private static int weight(String key,byte[] data){return data.length+key.length()*2+128;}
    private BufferedImage resource(String path)throws IOException{try(InputStream input=AxirRenderer.class.getResourceAsStream("/axir/"+path)){return input==null?null:ImageIO.read(input);}}
    private BufferedImage icon(String key,String material)throws IOException{
        String safe=key.matches("[a-z0-9_.-]{1,120}")?key:material.toLowerCase(Locale.ROOT).replace(' ','_');
        if(icons.containsKey(safe))return icons.get(safe);BufferedImage image=null;Path file=overrides.resolve(safe+".png");if(Files.isRegularFile(file)&&Files.size(file)<262144){try(InputStream in=Files.newInputStream(file)){image=boundedImage(in,256);}}
        if(image==null)image=resource("icons/"+safe+".png");if(image==null)image=resource("icons/"+material.toLowerCase(Locale.ROOT).replace(' ','_')+".png");
        int size=image==null?0:image.getWidth()*image.getHeight()*4,budget=Math.min(16*1024*1024,cap/2);
        while(!icons.isEmpty()&&(icons.size()>=1024||iconBytes+size>budget)){var it=icons.entrySet().iterator();BufferedImage old=it.next().getValue();if(old!=null)iconBytes-=old.getWidth()*old.getHeight()*4;it.remove();}
        if(size<=budget){icons.put(safe,image);iconBytes+=size;}return image;
    }
    private BufferedImage skin(String url)throws Exception{
        if(url==null||!url.matches("https://textures\\.minecraft\\.net/texture/[0-9a-fA-F]{40,128}"))return resource("steve.png");
        if(skins.containsKey(url))return skins.get(url);BufferedImage value=null;
        try{var response=http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(3)).GET().build(),HttpResponse.BodyHandlers.ofInputStream());try(InputStream input=response.body()){
            ScheduledFuture<?> deadline=deadlines.schedule(()->{try{input.close();}catch(IOException ignored){}},3,TimeUnit.SECONDS);
            try{if(response.statusCode()==200){byte[] data=input.readNBytes(131073);if(data.length<=131072)value=boundedImage(new ByteArrayInputStream(data),64);}}finally{deadline.cancel(false);}
        }}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}catch(IOException ignored){}
        if(value==null||value.getWidth()!=64||value.getHeight()!=64)value=resource("steve.png");if(skins.size()>=64)skins.clear();skins.put(url,value);return value;
    }
    private static BufferedImage boundedImage(InputStream in,int max)throws IOException{try(var stream=ImageIO.createImageInputStream(in)){if(stream==null)return null;var readers=ImageIO.getImageReaders(stream);if(!readers.hasNext())return null;var reader=readers.next();try{reader.setInput(stream);if(reader.getWidth(0)>max||reader.getHeight(0)>max)return null;return reader.read(0);}finally{reader.dispose();}}}
    private static void portrait(Graphics2D g,BufferedImage skin){if(skin==null)return;int x=45*3,y=11*3,k=6;part(g,skin,x,y,8,8,8,8,k);part(g,skin,x,y,40,8,8,8,k);part(g,skin,x,y+8*k,20,20,8,12,k);part(g,skin,x-4*k,y+8*k,44,20,4,12,k);part(g,skin,x+8*k,y+8*k,36,52,4,12,k);part(g,skin,x,y+20*k,4,20,4,12,k);part(g,skin,x+4*k,y+20*k,20,52,4,12,k);}
    private static void part(Graphics2D g,BufferedImage skin,int x,int y,int u,int v,int w,int h,int k){g.drawImage(skin,x,y,x+w*k,y+h*k,u,v,u+w,v+h,null);}
    @Override public void close(){worker.shutdownNow();http.shutdownNow();deadlines.shutdownNow();}
}
