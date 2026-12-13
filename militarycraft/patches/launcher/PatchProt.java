import jdk.internal.org.objectweb.asm.*;
import java.nio.file.*;
import java.util.*;

/**
 * Приваты: вставки вызовов ProtGuard.
 * 1) Начало методов установки warkit: при запрете вернуть false (или просто выйти для void), предмет остаётся.
 * 2) Обработчики ПКМ техники, ПВО, ТЦК-буса и артиллерии: после первой проверки «мой предмет?» результат
 *    пропускается через ProtGuard.item(Z, PlayerInteractEvent), при запрете обработчик считает предмет чужим.
 */
public class PatchProt {
    static final String G = "me/bibo/militarycraft/gear/warkit/weapon/ProtGuard";
    static final String W = "me/bibo/militarycraft/gear/warkit/weapon/";
    static final String PIE = "Lorg/bukkit/event/player/PlayerInteractEvent;";
    static int hits;

    public static void main(String[] a) throws Exception {
        String root = a[0], out = a[1];
        // начало метода -> guard
        head(root, out, W + "DeployableManager", "deployBarbed", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", "at", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", 2);
        head(root, out, W + "DeployableManager", "deployMaxim", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", "at", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", 2);
        head(root, out, W + "SentryManager", "deploy", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", "at", "(Lorg/bukkit/entity/Player;Lorg/bukkit/Location;)Z", 2);
        for (String m : new String[]{"placeTripwire", "placeC4", "placeProximityMine"})
            head(root, out, W + "ExplosivesManager", m, "(Lorg/bukkit/entity/Player;Lorg/bukkit/block/Block;Lorg/bukkit/block/BlockFace;)Z", "face", "(Lorg/bukkit/entity/Player;Lorg/bukkit/block/Block;Lorg/bukkit/block/BlockFace;)Z", 3);
        head(root, out, W + "ExplosivesManager", "buildFiringWall", "(Lorg/bukkit/entity/Player;)Z", "wall", "(Lorg/bukkit/entity/Player;)Z", 1);
        head(root, out, W + "TrenchService", "startDig", "(Lorg/bukkit/entity/Player;Lorg/bukkit/inventory/ItemStack;)V", "trench", "(Lorg/bukkit/entity/Player;)Z", 1);
        head(root, out, W + "TrenchService", "excavate", "(Lorg/bukkit/entity/Player;Z)V", "trench", "(Lorg/bukkit/entity/Player;)Z", 1);
        int heads = hits;
        if (heads != 9) throw new IllegalStateException("вставок в начало " + heads + " вместо 9");

        // обработчики ПКМ: класс, метод, имя проверки предмета
        String V = "me/bibo/militarycraft/vehicles/";
        String[][] t = {
            {V + "airship/listeners/PlacementListener", "onPlace", "isAirshipItem"},
            {V + "drone/listeners/PlacementListener", "onPlace", "isDroneItem"},
            {V + "helicopter/listeners/PlacementListener", "onPlace", "isHelicopterItem"},
            {V + "jet/listeners/PlacementListener", "onPlace", "isJetItem"},
            {V + "kamaz/listeners/PlacementListener", "onPlace", "isTruckItem"},
            {V + "moto/listeners/PlacementListener", "onPlace", "isMotorcycleItem"},
            {V + "pickup/listeners/PlacementListener", "onPlace", "isPickupItem"},
            {V + "tank/listeners/PlacementListener", "onPlace", "isTankItem"},
            {V + "train/listeners/PlacementListener", "onPlace", "is"},
            {"me/bibo/militarycraft/weapons/antiair/listeners/PlacementListener", "onPlace", "isTurretItem"},
            {"me/bibo/militarycraft/weapons/tckbus/TckBusPlacementListener", "onPlace", "isBusItem"},
            {"me/bibo/militarycraft/weapons/artillery/ArtilleryListener", "onPlayerInteract", "isItem"},
        };
        for (String[] r : t) {
            int before = hits;
            final String pred = r[2];
            patch(root, out, r[0], r[1], "(" + PIE + ")V", mv -> new MethodVisitor(Opcodes.ASM9, mv) {
                boolean done;
                public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {
                    super.visitMethodInsn(op, o, n, d, itf);
                    if (!done && op == Opcodes.INVOKESTATIC && n.equals(pred) && d.endsWith("Lorg/bukkit/inventory/ItemStack;)Z")) {
                        done = true;
                        hits++;
                        super.visitVarInsn(Opcodes.ALOAD, 1);
                        super.visitMethodInsn(Opcodes.INVOKESTATIC, G, "item", "(Z" + PIE + ")Z", false);
                    }
                }
            });
            if (hits != before + 1) throw new IllegalStateException("нет проверки " + pred + " в " + r[0]);
        }
        System.out.println("ok, вставок " + hits);
    }

    /** В начало метода: if (ProtGuard.<g>(args 1..n)) return false|return; */
    static void head(String root, String out, String cls, String name, String desc, String g, String gdesc, int nargs) throws Exception {
        Type[] args = Type.getArgumentTypes(desc);
        Type ret = Type.getReturnType(desc);
        patch(root, out, cls, name, desc, mv -> new MethodVisitor(Opcodes.ASM9, mv) {
            public void visitCode() {
                super.visitCode();
                Label go = new Label();
                for (int i = 1; i <= nargs; i++) super.visitVarInsn(Opcodes.ALOAD, i);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, G, g, gdesc, false);
                super.visitJumpInsn(Opcodes.IFEQ, go);
                if (ret == Type.BOOLEAN_TYPE) { super.visitInsn(Opcodes.ICONST_0); super.visitInsn(Opcodes.IRETURN); }
                else super.visitInsn(Opcodes.RETURN);
                super.visitLabel(go);
                List<Object> loc = new ArrayList<>();
                loc.add(cls);
                for (Type t : args) loc.add(t.getSort() == Type.OBJECT ? t.getInternalName() : t.getSort() == Type.BOOLEAN || t.getSort() == Type.INT ? Opcodes.INTEGER : null);
                if (loc.contains(null)) throw new IllegalStateException("тип аргумента " + desc);
                super.visitFrame(Opcodes.F_NEW, loc.size(), loc.toArray(), 0, new Object[0]);
                hits++;
            }
        });
    }

    interface Wrap { MethodVisitor wrap(MethodVisitor mv); }

    static void patch(String root, String out, String cls, String name, String desc, Wrap w) throws Exception {
        Path src = Paths.get(out, cls + ".class");
        if (!Files.exists(src)) src = Paths.get(root, cls + ".class");
        byte[] in = Files.readAllBytes(src);
        ClassReader cr = new ClassReader(in);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] ex) {
                MethodVisitor mv = super.visitMethod(acc, n, d, s, ex);
                return n.equals(name) && desc.equals(d) ? w.wrap(mv) : mv;
            }
        }, ClassReader.EXPAND_FRAMES);
        Path o = Paths.get(out, cls + ".class");
        Files.createDirectories(o.getParent());
        Files.write(o, cw.toByteArray());
    }
}
