package minecrafttransportsimulator.entities.instances;

import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import minecrafttransportsimulator.baseclasses.ComputedVariable;
import minecrafttransportsimulator.baseclasses.Point3D;
import minecrafttransportsimulator.entities.components.AEntityB_Existing;
import minecrafttransportsimulator.entities.components.AEntityD_Definable;
import minecrafttransportsimulator.jsondefs.JSONPart.RadarTargetType;
import minecrafttransportsimulator.mcinterface.IWrapperEntity;

/** A Minecraft living entity or an MTS entity currently displayed by a radar. */
final class RadarContact {
    private static final Pattern VARIABLE = Pattern.compile("radar_(living|ground|aircraft|missile)_([1-9][0-9]{0,8})_(detected|distance|direction|speed|altitude|angle)");
    final RadarTargetType type;
    final AEntityB_Existing entity;
    final IWrapperEntity living;
    long lastSeen;

    RadarContact(AEntityB_Existing entity) {
        this.entity = entity;
        this.living = null;
        this.type = entity instanceof EntityBullet ? RadarTargetType.MISSILE
            : ((EntityVehicleF_Physics) entity).definition.motorized.isAircraft ? RadarTargetType.AIRCRAFT : RadarTargetType.GROUND;
    }

    RadarContact(IWrapperEntity living) {
        this.entity = null;
        this.living = living;
        this.type = RadarTargetType.LIVING;
    }

    Point3D position() {
        return living != null ? living.getBounds().globalCenter : entity.position;
    }

    boolean isValid() {
        if (living != null) {
            return living.isValid();
        }
        return entity.isValid && (entity instanceof EntityBullet ? ((EntityBullet) entity).lastHit == null : !((EntityVehicleF_Physics) entity).outOfHealth);
    }

    /** Part and vehicle instruments use the same one-based, per-type contact numbering. */
    static ComputedVariable createVariable(AEntityD_Definable<?> source, String variable, Supplier<List<RadarContact>> contacts) {
        if (variable.equals("radar_count")) {
            return new ComputedVariable(source, variable, partialTicks -> contacts.get().size(), false);
        }
        Matcher matcher = VARIABLE.matcher(variable);
        if (!matcher.matches()) {
            return null;
        }
        RadarTargetType type = RadarTargetType.valueOf(matcher.group(1).toUpperCase(Locale.ROOT));
        int index = Integer.parseInt(matcher.group(2));
        String property = matcher.group(3);
        return new ComputedVariable(source, variable, partialTicks -> {
            int remaining = index;
            for (RadarContact contact : contacts.get()) {
                if (contact.type == type && --remaining == 0) {
                    return contact.getValue(source, property);
                }
            }
            return 0;
        }, false);
    }

    private double getValue(AEntityD_Definable<?> source, String property) {
        Point3D pos = position();
        if (source instanceof PartRadar && (property.equals("direction") || property.equals("angle"))) {
            Point3D angles = pos.copy().subtract(source.position).reOrigin(source.orientation).getAngles(true);
            return property.equals("direction") ? -angles.y : -angles.x;
        }
        switch (property) {
            case "detected":
                return 1;
            case "distance":
                return pos.distanceTo(source.position);
            case "direction":
                return source.orientation.angles.getClampedYDelta(Math.toDegrees(Math.atan2(pos.x - source.position.x, pos.z - source.position.z)));
            case "speed":
                return living != null ? living.getVelocity().length() : entity.velocity;
            case "altitude":
                return pos.y;
            case "angle":
                return Math.toDegrees(Math.atan2(pos.y - source.position.y, Math.hypot(pos.x - source.position.x, pos.z - source.position.z))) + source.orientation.angles.x;
            default:
                return 0;
        }
    }
}
