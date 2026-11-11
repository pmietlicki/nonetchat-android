package fr.pmietlicki.nonetchat.monitor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/** Snapshot of an already checked original native claim. Only policy reads and
 * its release observer run on platform; recorder callbacks read one atomic bit.
 * The bridge must bind its indexed original owner before acquiring any source. */
public final class RecordingPurposeAuthority implements SelectedRecordingProgram.Authority {
    public interface Platform {
        boolean isCurrentThread();
        boolean post(Runnable action);
        boolean currentOriginalClaim();
    }
    public interface Owner {
        void revoked();
        boolean released();
    }
    private final Platform platform;
    private final Consumer<RecordingPurposeAuthority> releaseObserver;
    private final AtomicBoolean accepting=new AtomicBoolean(true),held=new AtomicBoolean(true);
    private Owner owner;
    public RecordingPurposeAuthority(Platform platform,Consumer<RecordingPurposeAuthority> observer) {
        if(platform==null||observer==null||!platform.isCurrentThread()||!platform.currentOriginalClaim())
            throw new IllegalStateException("Original native recording purpose unavailable");
        this.platform=platform;releaseObserver=observer;
    }
    public synchronized void bind(Owner original) {
        if(original==null||owner!=null||!held.get())throw new IllegalStateException("Original recording owner already bound");
        owner=original;if(!accepting.get())original.revoked();
    }
    @Override public boolean current(){return accepting.get()&&held.get();}
    @Override public void confirm(Consumer<Boolean> completed) {
        if(completed==null)throw new IllegalArgumentException("Missing native continuation");
        AtomicBoolean delivered=new AtomicBoolean();
        Runnable action=()->{
            boolean valid=false;
            try{valid=current()&&platform.isCurrentThread()&&platform.currentOriginalClaim()&&current();}
            catch(RuntimeException error){valid=false;}
            if(!valid)retireForConfirmation();
            if(delivered.compareAndSet(false,true))completed.accept(valid);
        };
        try {
            if(platform.isCurrentThread()){action.run();return;}
            if(platform.post(action))return;
        }catch(RuntimeException error){/* A queued original may still run; fence it below. */}
        retireForConfirmation();if(delivered.compareAndSet(false,true))completed.accept(false);
    }
    private void retireForConfirmation() {
        try{retire();}catch(RuntimeException|Error ignored){
            // Admission is already false; keep its native owner held and always
            // finish the waiting native startup continuation with rejection.
        }
    }
    /** Platform poll/permission readback cannot revive a retired purpose. */
    public boolean revalidate() {
        if(!platform.isCurrentThread())throw new IllegalStateException("Native policy requires its platform thread");
        boolean valid=false;
        try{valid=current()&&platform.currentOriginalClaim()&&current();}catch(RuntimeException error){valid=false;}
        if(!valid)retire();return valid;
    }
    public void retire() {
        if(!accepting.compareAndSet(true,false))return;
        Owner original;synchronized(this){original=owner;}
        if(original!=null)original.revoked();
    }
    public boolean held(){return held.get();}
    /** Only the exact original native owner can acknowledge its positive drain. */
    public void released(Owner original) {
        boolean observe;
        synchronized(this){if(owner!=original||original==null||!original.released())throw new IllegalStateException("Original recording remains owned");observe=endHeld();}
        if(observe)observeReleased();
    }
    /** Constructor failure before bind acquired no source/file/native resource. */
    public void releaseUnused() {
        boolean observe;
        synchronized(this){if(owner!=null)throw new IllegalStateException("Original recording owner bound");observe=endHeld();}
        if(observe)observeReleased();
    }
    private boolean endHeld() {
        accepting.set(false);return held.compareAndSet(true,false);
    }
    private void observeReleased() {
        Runnable observe=()->{try{releaseObserver.accept(this);}catch(RuntimeException ignored){/* Native release is already positive. */}};
        try{if(platform.isCurrentThread())observe.run();else platform.post(observe);}
        catch(RuntimeException ignored){/* A detached UI cannot invalidate native closure. */}
    }
}
