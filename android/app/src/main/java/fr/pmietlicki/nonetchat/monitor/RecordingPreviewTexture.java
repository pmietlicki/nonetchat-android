package fr.pmietlicki.nonetchat.monitor;

import android.os.Looper;
import android.view.Surface;
import io.flutter.view.TextureRegistry;
import java.io.IOException;

/** Flutter owns every Surface returned here. Follow official TextureVideoPlayer:
 * clear/release the original player first, then release its SurfaceProducer.
 * Unlike a general movie player, a retired recording purpose never auto-resumes.
 */
public final class RecordingPreviewTexture implements TextureRegistry.SurfaceProducer.Callback {
    private final TextureRegistry registry;
    private final Runnable retirement;
    private TextureRegistry.SurfaceProducer producer;
    private boolean attempted,retired,releaseAttempted,released;
    private int width,height;

    public RecordingPreviewTexture(TextureRegistry registry,Runnable retirement) {
        if(registry==null||retirement==null)throw new IllegalArgumentException("Missing original recording texture");
        this.registry=registry;this.retirement=retirement;
    }
    private void thread() {
        if(Looper.myLooper()!=Looper.getMainLooper())throw new IllegalStateException("Recording texture requires Flutter platform thread");
    }
    public Surface prepare(int width,int height)throws IOException {
        thread();if(attempted||retired||releaseAttempted)throw new IOException("Original recording texture retired");
        // The independently inspected I420 size uses the existing decoded-frame budget.
        long y=Math.multiplyExact((long)width,height);
        long uv=Math.multiplyExact(((long)width+1)/2,((long)height+1)/2);
        if(width<=0||height<=0||y>RecordingFragmentTimeline.MAX_BYTES||uv>(RecordingFragmentTimeline.MAX_BYTES-y)/2)
            throw new IOException("Original recording image dimensions unavailable");
        attempted=true;
        producer=registry.createSurfaceProducer();
        if(producer==null||producer.id()<0)throw new IOException("Original Flutter recording texture unavailable");
        producer.setCallback(this);
        producer.setSize(width,height);
        if(retired)throw new IOException("Recording surface retired during preparation");
        this.width=width;this.height=height;
        Surface surface=producer.getSurface(); // Never cache or release Flutter's Surface.
        if(surface==null||retired)throw new IOException("Original recording surface unavailable");
        return surface;
    }
    public long id() {thread();return producer==null?-1:producer.id();}
    public int width() {return width;}
    public int height() {return height;}
    @Override public void onSurfaceAvailable() {thread();} // No restoration of a retired purpose.
    @Override public void onSurfaceCleanup() {
        thread();if(retired||releaseAttempted)return;
        retired=true;retirement.run(); // Synchronous player surface clear before returning to Flutter.
    }
    /** Caller positively released the original player and drained every source. */
    public void release()throws IOException {
        thread();retired=true;
        if(released)return;
        if(releaseAttempted)throw new IOException("Original recording texture release uncertain");
        releaseAttempted=true;
        if(producer!=null){producer.setCallback(null);producer.release();producer=null;}
        released=true;
    }
    public boolean released() {return released;}
}
