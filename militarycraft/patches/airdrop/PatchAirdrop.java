import jdk.internal.org.objectweb.asm.*;
import java.nio.file.*;

/**
 * Пули винтовки («Эмка»), пистолета и всего, что стреляет через GunService.fireBulletFrom, попадают в аирдроп
 * VolanSVO. Он висит на стойке для брони (тег airpig), а стойки фильтр целей пуль пропускал. Правится только
 * фильтр луча пули: общий isValidTarget не тронут, турели и часовые по аирдропу сами не стреляют.
 */
public class PatchAirdrop {
    public static void main(String[] a) throws Exception {
        String cls = "me/bibo/militarycraft/gear/warkit/weapon/GunService.class";
        ClassReader r = new ClassReader(Files.readAllBytes(Paths.get(a[0], cls)));
        ClassWriter w = new ClassWriter(r, 0);
        int[] hits = {0};
        r.accept(new ClassVisitor(Opcodes.ASM8, w) {
            public MethodVisitor visitMethod(int acc, String n, String d, String s, String[] e) {
                MethodVisitor mv = super.visitMethod(acc, n, d, s, e);
                if (!n.equals("lambda$fireBulletFrom$0") || !d.equals("(Lorg/bukkit/entity/Player;Lorg/bukkit/entity/Entity;)Z")) return mv;
                hits[0]++;
                return new MethodVisitor(Opcodes.ASM8, mv) {
                    public void visitCode() {
                        super.visitCode();
                        Label go = new Label();
                        visitVarInsn(Opcodes.ALOAD, 1);
                        visitMethodInsn(Opcodes.INVOKEINTERFACE, "org/bukkit/entity/Entity", "getScoreboardTags", "()Ljava/util/Set;", true);
                        visitLdcInsn("airpig");
                        visitMethodInsn(Opcodes.INVOKEINTERFACE, "java/util/Set", "contains", "(Ljava/lang/Object;)Z", true);
                        visitJumpInsn(Opcodes.IFEQ, go);
                        visitInsn(Opcodes.ICONST_1);
                        visitInsn(Opcodes.IRETURN);
                        visitLabel(go);
                        visitFrame(Opcodes.F_SAME, 0, null, 0, null);
                    }
                    public void visitMaxs(int st, int lo) { super.visitMaxs(Math.max(2, st), lo); }
                };
            }
        }, 0);
        if (hits[0] != 1) throw new IllegalStateException("вставок " + hits[0]);
        Path out = Paths.get(a[1], cls);
        Files.createDirectories(out.getParent());
        Files.write(out, w.toByteArray());
        System.out.println("ok");
    }
}
