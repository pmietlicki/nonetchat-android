package fr.pmietlicki.nonetchat.monitor;
import android.os.Handler;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.exoplayer.Renderer;
import androidx.media3.exoplayer.RenderersFactory;
import androidx.media3.exoplayer.audio.AudioRendererEventListener;
import androidx.media3.exoplayer.metadata.MetadataOutput;
import androidx.media3.exoplayer.text.TextOutput;
import androidx.media3.exoplayer.video.VideoRendererEventListener;
import java.util.ArrayList;
import java.util.List;

/** Own the original factory/renderers; no codec selection or implementation here. */
@UnstableApi
public final class RecordingPreviewRenderers implements RenderersFactory {
    private final RenderersFactory original;
    private final List<RecordingPreviewRenderer> owned=new ArrayList<>();
    private boolean attempted,created;
    private Renderer[] originalRenderers;
    public RecordingPreviewRenderers(RenderersFactory original){if(original==null)throw new IllegalArgumentException("Missing original preview factory");this.original=original;}
    @Override public Renderer[] createRenderers(Handler handler,VideoRendererEventListener video,
            AudioRendererEventListener audio,TextOutput text,MetadataOutput metadata) {
        if(attempted)throw new IllegalStateException("Original preview renderers already created");
        attempted=true;Renderer[] originals=original.createRenderers(handler,video,audio,text,metadata);
        originalRenderers=originals;
        Renderer[] result=new Renderer[originals.length];
        for(int i=0;i<result.length;i++){RecordingPreviewRenderer value=new RecordingPreviewRenderer(originals[i]);owned.add(value);result[i]=value;}
        created=true;return result;
    }
    public boolean released(){
        if(!attempted)return true;
        if(!created)return false;
        for(RecordingPreviewRenderer value:owned)if(!value.released())return false;
        return true;
    }
}
