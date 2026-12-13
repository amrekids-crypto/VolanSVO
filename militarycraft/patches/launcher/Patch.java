import jdk.internal.org.objectweb.asm.*;
import java.nio.file.*;

/** Патч гранатомёта: WeaponConfig (магазин 10), GunService.startReload, GrenadeService$2.run, Ticker.run. */
public class Patch {
    static final String LT = "me/bibo/militarycraft/gear/warkit/weapon/LauncherTweaks";
    static int hits;

    public static void main(String[] a) throws Exception {
        String root = a[0], out = a[1];
        patch(root, out, "me/bibo/militarycraft/gear/warkit/weapon/WeaponConfig.class", "<init>", null, mv -> new MethodVisitor(Opcodes.ASM9, mv) {
            boolean armed;
            public void visitLdcInsn(Object v) { super.visitLdcInsn(v); if ("weapons.grenade-launcher.magazine".equals(v)) armed = true; }
            public void visitMethodInsn(int op, String o, String n, String d, boolean itf) {
                super.visitMethodInsn(op, o, n, d, itf);
                if (armed && n.equals("getInt")) { armed = false; hits++; super.visitMethodInsn(Opcodes.INVOKESTATIC, LT, "mag", "(I)I", false); }
            }
        });
        patch(root, out, "me/bibo/militarycraft/gear/warkit/weapon/GunService.class", "startReload", "(Lorg/bukkit/entity/Player;Ljava/lang/String;ID)V", mv -> new MethodVisitor(Opcodes.ASM9, mv) {
            public void visitCode() {
                super.visitCode();
                Label go = new Label();
                super.visitVarInsn(Opcodes.ALOAD, 2);
                super.visitMethodInsn(Opcodes.INVOKESTATIC, LT, "blockReload", "(Ljava/lang/String;)Z", false);
                super.visitJumpInsn(Opcodes.IFEQ, go);
                super.visitInsn(Opcodes.RETURN);
                super.visitLabel(go);
                super.visitFrame(Opcodes.F_NEW, 5, new Object[]{"me/bibo/militarycraft/gear/warkit/weapon/GunService", "org/bukkit/entity/Player", "java/lang/String", Opcodes.INTEGER, Opcodes.DOUBLE}, 0, new Object[0]);
                hits++;
            }
        });
        patch(root, out, "me/bibo/militarycraft/gear/warkit/weapon/GrenadeService$2.class", "run", "()V", mv -> new MethodVisitor(Opcodes.ASM9, mv) {
            public void visitJumpInsn(int op, Label l) {
                if (op != Opcodes.IF_ICMPLT) { super.visitJumpInsn(op, l); return; }
                hits++;
                String c = "me/bibo/militarycraft/gear/warkit/weapon/GrenadeService$2";
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitFieldInsn(Opcodes.GETFIELD, c, "val$proj", "Lorg/bukkit/entity/BlockDisplay;");
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitFieldInsn(Opcodes.GETFIELD, c, "val$shooter", "Lorg/bukkit/entity/Player;");
                super.visitMethodInsn(Opcodes.INVOKESTATIC, LT, "due", "(IILorg/bukkit/entity/BlockDisplay;Lorg/bukkit/entity/Player;)Z", false);
                super.visitJumpInsn(Opcodes.IFEQ, l);
            }
        });
        patch(root, out, "me/bibo/militarycraft/gear/warkit/Ticker.class", "run", "()V", mv -> new MethodVisitor(Opcodes.ASM9, mv) {
            public void visitCode() {
                super.visitCode();
                super.visitVarInsn(Opcodes.ALOAD, 0);
                super.visitFieldInsn(Opcodes.GETFIELD, "me/bibo/militarycraft/gear/warkit/Ticker", "plugin", "Lme/bibo/militarycraft/gear/warkit/WarKitRuntime;");
                super.visitMethodInsn(Opcodes.INVOKESTATIC, LT, "tick", "(Lme/bibo/militarycraft/gear/warkit/WarKitRuntime;)V", false);
                hits++;
            }
        });
        if (hits != 4) throw new IllegalStateException("точек патча " + hits + " вместо 4");
        System.out.println("ok");
    }

    interface Wrap { MethodVisitor wrap(MethodVisitor mv); }

    static void patch(String root, String out, String cls, String name, String desc, Wrap w) throws Exception {
        byte[] in = Files.readAllBytes(Paths.get(root, cls));
        ClassReader cr = new ClassReader(in);
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cr.accept(new ClassVisitor(Opcodes.ASM9, cw) {
            public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] ex) {
                MethodVisitor mv = super.visitMethod(acc, n, d, s, ex);
                return n.equals(name) && (desc == null || desc.equals(d)) ? w.wrap(mv) : mv;
            }
        }, ClassReader.EXPAND_FRAMES);
        Path o = Paths.get(out, cls);
        Files.createDirectories(o.getParent());
        Files.write(o, cw.toByteArray());
    }
}
