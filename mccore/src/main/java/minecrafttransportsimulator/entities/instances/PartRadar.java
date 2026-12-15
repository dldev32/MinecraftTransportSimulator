package minecrafttransportsimulator.entities.instances;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import minecrafttransportsimulator.baseclasses.BoundingBox;
import minecrafttransportsimulator.baseclasses.ComputedVariable;
import minecrafttransportsimulator.baseclasses.Point3D;
import minecrafttransportsimulator.entities.components.AEntityB_Existing;
import minecrafttransportsimulator.entities.components.AEntityF_Multipart;
import minecrafttransportsimulator.items.instances.ItemPartRadar;
import minecrafttransportsimulator.jsondefs.JSONPart.JSONPartRadar;
import minecrafttransportsimulator.jsondefs.JSONPart.RadarTargetType;
import minecrafttransportsimulator.jsondefs.JSONPartDefinition;
import minecrafttransportsimulator.mcinterface.IWrapperEntity;
import minecrafttransportsimulator.mcinterface.IWrapperNBT;
import minecrafttransportsimulator.mcinterface.IWrapperPlayer;

public final class PartRadar extends APart {
    private static final int SCAN_INTERVAL = 4;
    private static final double ANGLE_EPSILON = 1E-8;
    private static final double DEGREES_PER_TICK_PER_RPM = 360D / (60 * 20);
    final List<RadarContact> contacts = new ArrayList<>();
    private final Map<Object, RadarContact> tracked = new HashMap<>();
    private final List<RadarContact> candidates = new ArrayList<>();
    private final Comparator<RadarContact> byDistance = Comparator.comparingDouble(contact -> contact.position().distanceTo(position));
    private final Point3D relative = new Point3D();
    private final Point3D segmentStart = new Point3D();
    private final Point3D segmentDelta = new Point3D();
    private long lastScan = -1;
    private double rotation;
    private double sweep;

    public PartRadar(AEntityF_Multipart<?> entityOn, IWrapperPlayer placingPlayer, JSONPartDefinition placementDefinition, ItemPartRadar item, IWrapperNBT data) {
        super(entityOn, placingPlayer, placementDefinition, item, data);
    }

    boolean isOperating() {
        return isValid && isActiveVar.isActive && !outOfHealth && !isSpareVar.isActive && !masterEntity.outOfHealth;
    }

    @Override
    public void update() {
        super.update();
        if (!isOperating()) {
            clearContacts();
            return;
        }

        JSONPartRadar radar = definition.radar;
        long tick = world.getTickCount();
        double step = radar.rpm * DEGREES_PER_TICK_PER_RPM;
        rotation = (tick * (step % 360)) % 360;
        if (lastScan >= 0 && tick >= lastScan && tick - lastScan < SCAN_INTERVAL) {
            if (contacts.removeIf(contact -> !contact.isValid() || (contact.living != null && !canTrackLiving(contact.living)) || !inRange(contact.position(), radar))) {
                publishContacts();
            }
            return;
        }

        // Include the entire arc since the previous scan, even for beams narrower than a step.
        sweep = lastScan < 0 || tick < lastScan ? 0 : Math.min(360, (tick - lastScan) * step);
        lastScan = tick;
        boolean aircraft = radar.targetTypes.contains(RadarTargetType.AIRCRAFT);
        boolean ground = radar.targetTypes.contains(RadarTargetType.GROUND);
        if (aircraft || ground) {
            for (EntityVehicleF_Physics vehicle : world.getEntitiesOfType(EntityVehicleF_Physics.class)) {
                if (vehicle != masterEntity && vehicle.isValid && !vehicle.outOfHealth && (vehicle.definition.motorized.isAircraft ? aircraft : ground)) {
                    consider(vehicle, null, vehicle.position, radar);
                }
            }
        }
        if (radar.targetTypes.contains(RadarTargetType.MISSILE)) {
            for (EntityBullet bullet : world.getEntitiesOfType(EntityBullet.class)) {
                if (bullet.isValid && bullet.lastHit == null && bullet.definition.bullet.turnRate > 0 && bullet.gun.masterEntity != masterEntity) {
                    consider(bullet, null, bullet.position, radar);
                }
            }
        }
        if (radar.targetTypes.contains(RadarTargetType.LIVING)) {
            for (IWrapperEntity living : world.getEntitiesWithin(new BoundingBox(position, radar.maxRange))) {
                if (living.isValid() && canTrackLiving(living)) {
                    consider(null, living, living.getBounds().globalCenter, radar);
                }
            }
        }

        // Check obstructions only for contacts that can still fit under the shared limit.
        candidates.sort(byDistance);
        contacts.clear();
        for (RadarContact contact : candidates) {
            if (contact.lastSeen != tick || hasClearPath(contact.position(), radar)) {
                contacts.add(contact);
                if (contacts.size() == radar.maxTargets) {
                    break;
                }
            }
        }
        candidates.clear();
        publishContacts();
    }

    private boolean canTrackLiving(IWrapperEntity living) {
        if (living.getWorld() != world || (living instanceof IWrapperPlayer && ((IWrapperPlayer) living).isSpectator())
            || (masterEntity instanceof EntityPlayerGun && ((EntityPlayerGun) masterEntity).player == living)) {
            return false;
        }
        AEntityB_Existing riding = living.getEntityRiding();
        return riding != masterEntity && !(riding instanceof APart && ((APart) riding).masterEntity == masterEntity);
    }

    private boolean inRange(Point3D pos, JSONPartRadar radar) {
        double distance = position.distanceTo(pos);
        return distance >= radar.minRange && distance <= radar.maxRange;
    }

    private void consider(AEntityB_Existing entity, IWrapperEntity living, Point3D pos, JSONPartRadar radar) {
        if (!inRange(pos, radar)) {
            return;
        }
        relative.set(pos).subtract(position).reOrigin(orientation).getAngles(true);
        if (Math.abs(relative.x) > radar.verticalAngle / 2 + ANGLE_EPSILON) {
            return;
        }
        RadarContact contact = tracked.get(living != null ? living : entity);
        if (Math.abs(relative.getClampedYDelta(rotation - sweep / 2)) <= (radar.horizontalAngle + sweep) / 2 + ANGLE_EPSILON) {
            if (contact == null) {
                contact = living != null ? new RadarContact(living) : new RadarContact(entity);
            }
            contact.lastSeen = lastScan;
            candidates.add(contact);
        } else if (contact != null && radar.rpm > 0 && (lastScan - contact.lastSeen) * radar.rpm * DEGREES_PER_TICK_PER_RPM < 360) {
            // Keep a rotating radar's previous contact until the next pass, for at most one turn.
            candidates.add(contact);
        }
    }

    private boolean hasClearPath(Point3D pos, JSONPartRadar radar) {
        double distance = position.distanceTo(pos);
        if (distance <= radar.maxRange * radar.blockPenetration) {
            return true;
        }

        // A ray trace can load chunks. Check each crossed chunk first, even when flying above build height.
        if (!chunksLoaded(pos)) {
            return false;
        }
        // Older Minecraft versions stop a trace after 200 block crossings.
        int segments = (int) Math.ceil(distance / 96);
        segmentDelta.set(pos).subtract(position).scale(1D / segments);
        segmentStart.set(position);
        for (int i = 0; i < segments; ++i) {
            if (world.getBlockHit(segmentStart, segmentDelta) != null) {
                return false;
            }
            segmentStart.add(segmentDelta);
        }
        return true;
    }

    private boolean chunksLoaded(Point3D end) {
        int x = (int) Math.floor(position.x / 16);
        int z = (int) Math.floor(position.z / 16);
        int endX = (int) Math.floor(end.x / 16);
        int endZ = (int) Math.floor(end.z / 16);
        int stepX = Integer.compare(endX, x);
        int stepZ = Integer.compare(endZ, z);
        double dx = end.x - position.x;
        double dz = end.z - position.z;
        // Walk chunk boundaries in order along the segment, testing only the columns it enters.
        double probeHeight = Math.min(64, world.getMaxHeight() - 1);
        while (world.chunkLoaded(relative.set(x * 16, probeHeight, z * 16))) {
            if (x == endX && z == endZ) {
                return true;
            }
            double nextX = x == endX ? Double.POSITIVE_INFINITY : ((stepX > 0 ? x + 1 : x) * 16 - position.x) / dx;
            double nextZ = z == endZ ? Double.POSITIVE_INFINITY : ((stepZ > 0 ? z + 1 : z) * 16 - position.z) / dz;
            if (nextX <= nextZ) {
                x += stepX;
            }
            if (nextZ <= nextX) {
                z += stepZ;
            }
        }
        return false;
    }

    private void publishContacts() {
        if (vehicleOn != null) {
            vehicleOn.invalidateRadarContacts();
        }
        tracked.clear();
        aircraftOnRadar.clear();
        groundersOnRadar.clear();
        for (RadarContact contact : contacts) {
            tracked.put(contact.living != null ? contact.living : contact.entity, contact);
            if (contact.entity instanceof EntityVehicleF_Physics) {
                EntityVehicleF_Physics vehicle = (EntityVehicleF_Physics) contact.entity;
                (vehicle.definition.motorized.isAircraft ? aircraftOnRadar : groundersOnRadar).add(vehicle);
                if (!vehicle.radarsTracking.contains(this)) {
                    vehicle.radarsTracking.add(this);
                }
            }
        }
    }

    private void clearContacts() {
        if (lastScan >= 0) {
            lastScan = -1;
            contacts.clear();
            publishContacts();
        }
    }

    @Override
    public void remove() {
        clearContacts();
        super.remove();
    }

    @Override
    public ComputedVariable createComputedVariable(String variable, boolean createDefaultIfNotPresent) {
        if (variable.equals("radar_rotation")) {
            return new ComputedVariable(this, variable, partialTicks -> isOperating() ? (rotation + partialTicks * definition.radar.rpm * DEGREES_PER_TICK_PER_RPM) % 360 : rotation, true);
        }
        if (variable.equals("radar_active")) {
            return new ComputedVariable(this, variable, partialTicks -> isOperating() ? 1 : 0, false);
        }
        if (variable.startsWith("radar_")) {
            ComputedVariable contact = RadarContact.createVariable(this, variable, () -> contacts);
            if (contact != null) {
                return contact;
            }
        }
        return super.createComputedVariable(variable, createDefaultIfNotPresent);
    }
}
