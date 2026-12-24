package ca.atlasengine.multipart.animationpack;

import net.minestom.server.coordinate.Point;
import net.minestom.server.coordinate.Vec;
import net.minestom.server.entity.MetadataDef;
import net.minestom.server.network.packet.server.play.EntityMetaDataPacket;

/**
 * The carrier's translation as a vanilla client interpolates it. A new target, or any other change
 * of the render state, starts from the progress of the last frame that was drawn.
 */
public final class VanillaDisplayClock {
    private Point from=Vec.ZERO,to=Vec.ZERO,nextTo=Vec.ZERO;
    private int ticks,startTick,duration,nextDuration;
    private double drawn;
    private boolean started,changed,fresh=true;
    private float width,height;

    public void receive(EntityMetaDataPacket packet) {
        for(var entry:packet.entries().entrySet()) {
            int id=entry.getKey();var value=entry.getValue().value();
            if(id==MetadataDef.Display.INTERPOLATION_DELAY.index())started=true;
            else if(id==MetadataDef.Display.TRANSFORMATION_INTERPOLATION_DURATION.index())nextDuration=(int)value;
            else if(id==MetadataDef.Display.TRANSLATION.index()){nextTo=(Point)value;changed=true;}
            else if(id==MetadataDef.ItemDisplay.DISPLAYED_ITEM.index())changed=true;
            else if(id==MetadataDef.Display.WIDTH.index())width=(float)value;
            else if(id==MetadataDef.Display.HEIGHT.index())height=(float)value;
        }
    }
    public void tick() {
        ticks++;
        if(started){startTick=ticks;started=false;}
        duration=nextDuration;
        if(!changed)return;
        changed=false;
        from=duration==0 || fresh?nextTo:at(drawn);to=nextTo;fresh=false;
    }
    /** False for a display that is drawn wherever the camera looks. */
    public boolean culled(){return width!=0 && height!=0;}
    private Point at(double progress){return from.add(to.sub(from).mul(progress));}
    /** Draws a frame {@code partial} into the tick; returns the sequence the shader reads, near {@code reference}. */
    public double draw(double partial,int reference) {
        double progress=1;
        if(duration>0)drawn=progress=Math.clamp((ticks-startTick+partial)/duration,0,1);
        var point=at(progress);
        double step=2*Math.PI/NativeOrbitClock.PERIOD,angle=Math.atan2(point.z(),point.x())-reference*step;
        return reference+Math.IEEEremainder(angle,2*Math.PI)/step;
    }
}
