package com.vitalink.printer.client.library;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.core.Direction;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/** Orthographic CPU z-buffer. Captured texels are ABGR, matching NativeImage.
 * A fixed staging buffer and shared palette meshes keep memory independent of face count. */
final class ModelRaster {
    private final Thumbnails.Geometry geo;
    private final ModelCapture.Shape[] palette;
    private final int samples, width, height, dx, dz, flip;
    private final int[] image;
    private final float[] depth;
    private final Int2IntOpenHashMap cells;
    private final float[] vertex = new float[20];
    private float scale, x0, y0;
    private int budget=440_000;

    ModelRaster(Thumbnails.Geometry geo, int angle) {
        this.geo=geo;
        palette=geo.detail.shapes;
        int n=geo.info.blocks();
        samples = n<=1024?3:n<=8192?2:1;
        width=Thumbnails.W*samples;
        height=Thumbnails.H*samples;
        image=new int[width*height];
        depth=new float[image.length];
        Arrays.fill(depth,Float.NEGATIVE_INFINITY);
        cells=new Int2IntOpenHashMap(n);
        cells.defaultReturnValue(-1);
        dx=angle==1||angle==2?-1:1;
        dz=angle>=2?-1:1;
        flip=angle%2==0?1:-1;
    }

    private float horizontal(float x, float z) { return (dx*x-dz*z)*flip; }
    private float vertical(float x, float y, float z) { return (dx*x+dz*z)*.5f-y; }

    private void bounds(BooleanSupplier cancelled) {
        float[][] boxes=new float[palette.length][];
        for(int i=0;i<palette.length;i++) {
            if (geo.costs.counts()[i]==0) continue;
            float[] b=boxes[i]=new float[]{1e5f,1e5f,-1e5f,-1e5f};
            if(palette[i]==null) {
                b[0]=horizontal(.5f,.5f)-1;b[1]=vertical(.5f,.5f,.5f)-1;
                b[2]=b[0]+2;b[3]=b[1]+2;
                continue;
            }
            for(var q:palette[i].faces()) {
                var v=q.xyzuV();
                for(int p=0;p<20;p+=5) {
                    float u=horizontal(v[p],v[p+2]), w=vertical(v[p],v[p+1],v[p+2]);
                    b[0]=Math.min(b[0],u);b[1]=Math.min(b[1],w);b[2]=Math.max(b[2],u);b[3]=Math.max(b[3],w);
                }
            }
        }
        float minX=1e5f,minY=1e5f,maxX=-1e5f,maxY=-1e5f;
        for(int i=0;i<geo.info.blocks();i++) {
            if((i&1023)==0 && cancelled.getAsBoolean()) throw new CancellationException();
            int pos=geo.positions[i], type=geo.types[i];
            cells.put(pos,type);
            int x=PreviewDecoder.x(pos),y=PreviewDecoder.y(pos),z=PreviewDecoder.z(pos);
            float u=horizontal(x,z),v=vertical(x,y,z);
            var b=boxes[type];
            minX=Math.min(minX,u+b[0]); minY=Math.min(minY,v+b[1]);
            maxX=Math.max(maxX,u+b[2]); maxY=Math.max(maxY,v+b[3]);
        }
        scale=Math.min((width-6*samples)/Math.max(.25f,maxX-minX),(height-6*samples)/Math.max(.25f,maxY-minY));
        x0=(width-(maxX+minX)*scale)*.5f;
        y0=(height-(maxY+minY)*scale)*.5f;
    }

    private boolean hidden(int x,int y,int z,Direction face) {
        if(face.getStepX()*dx+face.getStepY()+face.getStepZ()*dz<0)return true;
        x+=face.getStepX();y+=face.getStepY();z+=face.getStepZ();
        if(x<0||y<0||z<0||x>=geo.sx||y>=geo.sy||z>=geo.sz)return false;
        int type=cells.get(x|y<<10|z<<20);
        return type>=0 && palette[type]!=null && palette[type].solid();
    }

    Thumbnails.Image render(BooleanSupplier cancelled) {
        bounds(cancelled);
        for(int i=0;i<geo.info.blocks();i++) {
            if((i&127)==0 && cancelled.getAsBoolean())throw new CancellationException();
            int pos=geo.positions[i],type=geo.types[i];
            int x=PreviewDecoder.x(pos),y=PreviewDecoder.y(pos),z=PreviewDecoder.z(pos);
            var shape=palette[type];
            if(shape==null || budget<=0 || samples==1 && shape.faces().length>128) {
                voxel(x,y,z,geo.colors[type]);
                continue;
            }
            for(var face:shape.faces()) {
                if(face.side()!=null && hidden(x,y,z,face.side()))continue;
                var src=face.xyzuV();
                for(int j=0;j<20;j+=5) {
                    float px=x+src[j],py=y+src[j+1],pz=z+src[j+2];
                    vertex[j]=x0+horizontal(px,pz)*scale;
                    vertex[j+1]=y0+vertical(px,py,pz)*scale;
                    vertex[j+2]=dx*px+py+dz*pz;
                    vertex[j+3]=src[j+3];vertex[j+4]=src[j+4];
                }
                float light=.66f + Math.max(0,face.ny())*.34f + Math.abs(face.nx())*.16f;
                triangle(0,5,10,face,light);
                triangle(0,10,15,face,light);
                budget--;
            }
        }
        if (samples==1) return new Thumbnails.Image(geo.info,image);
        int[] pixels=new int[Thumbnails.W*Thumbnails.H];
        for(int y=0;y<Thumbnails.H;y++)for(int x=0;x<Thumbnails.W;x++){
            int r=0,g=0,b=0,a=0;
            for(int j=0;j<samples;j++)for(int i=0;i<samples;i++){
                int c=image[(y*samples+j)*width+x*samples+i];
                if(c==0)continue;
                r+=c&255;g+=c>>>8&255;b+=c>>>16&255;a++;
            }
            if(a>0) pixels[y*Thumbnails.W+x]=(Math.min(255,340*a/(samples*samples))<<24)|(b/a<<16)|(g/a<<8)|r/a;
        }
        return new Thumbnails.Image(geo.info,pixels);
    }

    private void triangle(int a,int b,int c,ModelCapture.Face face,float light) {
        float ax=vertex[a],ay=vertex[a+1],bx=vertex[b]-ax,by=vertex[b+1]-ay,cx=vertex[c]-ax,cy=vertex[c+1]-ay;
        float det=bx*cy-by*cx;
        if(Math.abs(det)<1e-5f)return;
        float inv=1/det;
        int x1=Math.max(0,(int)Math.min(ax,Math.min(vertex[b],vertex[c])));
        int x2=Math.min(width-1,(int)Math.max(ax,Math.max(vertex[b],vertex[c])));
        int y1=Math.max(0,(int)Math.min(ay,Math.min(vertex[b+1],vertex[c+1])));
        int y2=Math.min(height-1,(int)Math.max(ay,Math.max(vertex[b+1],vertex[c+1])));
        var tex=face.texture();
        int tint=face.tint();
        for(int y=y1;y<=y2;y++)for(int x=x1;x<=x2;x++) {
            float px=x+.5f-ax,py=y+.5f-ay;
            float s=(px*cy-py*cx)*inv,t=(py*bx-px*by)*inv,u=1-s-t;
            if(s<-.00001f||t<-.00001f||u<-.00001f)continue;
            int index=y*width+x;
            float d=u*vertex[a+2]+s*vertex[b+2]+t*vertex[c+2];
            if(d<depth[index]-.00001f)continue;
            int tx=(int)((u*vertex[a+3]+s*vertex[b+3]+t*vertex[c+3])*tex.w());
            int ty=(int)((u*vertex[a+4]+s*vertex[b+4]+t*vertex[c+4])*tex.h());
            int raw=tex.pixels()[Math.clamp(ty,0,tex.h()-1)*tex.w()+Math.clamp(tx,0,tex.w()-1)];
            if(raw>>>24<40)continue;
            int r=(int)((raw&255)*(tint>>>16&255)*light/255);
            int g=(int)((raw>>>8&255)*(tint>>>8&255)*light/255);
            int blue=(int)((raw>>>16&255)*(tint&255)*light/255);
            depth[index]=d;
            image[index]=0xff000000|(Math.min(255,blue)<<16)|(Math.min(255,g)<<8)|Math.min(255,r);
        }
    }

    private void voxel(int x,int y,int z,int color) {
        float cx=x0+horizontal(x+.5f,z+.5f)*scale, cy=y0+vertical(x+.5f,y+.5f,z+.5f)*scale;
        float r=Math.max(.76f,scale),d=dx*(x+.5f)+dz*(z+.5f)+y+.5f;
        for(int v=Math.max(0,(int)(cy-r));v<Math.min(height,cy+r);v++)
            for(int u=Math.max(0,(int)(cx-r));u<Math.min(width,cx+r);u++){
                int i=v*width+u;
                float ax=Math.abs(u+.5f-cx), ay=v+.5f-cy;
                if(d<depth[i]||ax>r||Math.abs(ay)>r-.5f*ax)continue;
                depth[i]=d;
                image[i]=Thumbnails.Geometry.lit(color,ay<-.5f*ax?256:u+.5f<cx?205:155);
            }
    }
}
