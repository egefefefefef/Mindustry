package mindustry.server;

import arc.ApplicationListener;
import arc.backend.headless.HeadlessApplication;
import arc.func.Cons;

import java.util.ArrayDeque;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Isolated child main loop with an experimental bounded game-task barrier.
 * Control posts bypass the barrier; ordinary application posts wait until it
 * is released. This does not coordinate the parent world or shared inventory.
 */
final class CaveBarrierApplication extends HeadlessApplication{
    private static final int maxPending = 4096;
    private final ArrayDeque<Runnable> held = new ArrayDeque<>();
    private final AtomicInteger pending = new AtomicInteger();
    private final AtomicBoolean overflow = new AtomicBoolean();
    private boolean frozen;

    CaveBarrierApplication(ApplicationListener listener, Cons<Throwable> errors){
        super(listener, errors);
        // The superclass constructor calls initialize before subclass fields
        // exist. Start only after the queue and counters are initialized.
        super.initialize();
    }

    @Override protected void initialize(){ /* started at end of constructor */ }

    @Override public void post(Runnable task){
        if(task == null) throw new IllegalArgumentException("Missing cave task");
        if(pending.incrementAndGet() > maxPending){
            pending.decrementAndGet();
            if(overflow.compareAndSet(false, true)){
                postControl(() -> { throw new IllegalStateException("Cave barrier task queue overflow"); });
            }
            return;
        }
        super.post(() -> {
            if(frozen){
                held.addLast(task);
            }else{
                pending.decrementAndGet();
                task.run();
            }
        });
    }

    void postControl(Runnable task){ super.post(task); }

    @Override public void defaultUpdate(){
        // A frozen world must not advance Arc's global clock in the background.
        if(!frozen) super.defaultUpdate();
    }

    boolean frozen(){ return frozen; }

    void freeze(){
        if(Thread.currentThread() != getMainThread() || frozen) throw new IllegalStateException("Invalid cave barrier state");
        frozen = true;
    }

    void drainFrozen(){
        if(Thread.currentThread() != getMainThread() || !frozen) throw new IllegalStateException("Invalid cave barrier state");
        // Tasks posted while draining are wrapped and run in a later queue pass.
        while(!held.isEmpty()){
            Runnable task = held.removeFirst();
            pending.decrementAndGet();
            task.run();
        }
    }

    void resume(){
        drainFrozen();
        frozen = false;
    }
}
