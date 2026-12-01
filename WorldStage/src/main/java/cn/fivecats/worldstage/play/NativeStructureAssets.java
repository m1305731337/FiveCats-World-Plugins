package cn.fivecats.worldstage.play;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import org.bukkit.Bukkit;

/** Small native Java structure templates. Operators can replace any generated .nbt file. */
public final class NativeStructureAssets {
  record Piece(int x, int y, int z, String block) {}

  private NativeStructureAssets() {}

  public static void install(File directory) throws IOException {
    Path dir = directory.toPath();
    Files.createDirectories(dir);
    List<Piece> meteor = new ArrayList<>(), wonder = new ArrayList<>(), supply = new ArrayList<>();
    for (int x = 0; x < 5; x++)
      for (int z = 0; z < 5; z++) {
        int d = Math.abs(x - 2) + Math.abs(z - 2);
        if (d <= 3) meteor.add(new Piece(x, 0, z, d == 2 ? "magma_block" : "blackstone"));
        wonder.add(new Piece(x, 0, z, d <= 2 ? "polished_andesite" : "stone_bricks"));
        if (d == 4) wonder.add(new Piece(x, 1, z, "chiseled_stone_bricks"));
      }
    meteor.add(new Piece(2, 1, 2, "chest"));
    wonder.add(new Piece(2, 1, 2, "chiseled_copper"));
    wonder.add(new Piece(2, 2, 2, "lightning_rod"));
    supply.add(new Piece(0, 0, 0, "oak_log"));
    supply.add(new Piece(2, 0, 0, "oak_log"));
    for (int x = 0; x < 3; x++) supply.add(new Piece(x, 1, 0, "spruce_planks"));
    supply.add(new Piece(1, 0, 1, "chest"));
    supply.add(new Piece(3, 0, 1, "hay_block"));
    write(dir.resolve("meteor.nbt"), 5, 2, 5, meteor);
    write(dir.resolve("wonder.nbt"), 5, 3, 5, wonder);
    write(dir.resolve("supply.nbt"), 4, 2, 2, supply);
  }

  private static void write(Path target, int width, int height, int length, List<Piece> parts)
      throws IOException {
    if (Files.exists(target)) return;
    Path temp = Files.createTempFile(target.getParent(), ".ws-template-", ".nbt");
    try {
      try (DataOutputStream out =
          new DataOutputStream(
              new BufferedOutputStream(new GZIPOutputStream(Files.newOutputStream(temp))))) {
        tag(out, 10, "");
        tag(out, 3, "DataVersion");
        out.writeInt(Bukkit.getUnsafe().getDataVersion());
        vector(out, "size", width, height, length);
        List<String> palette = parts.stream().map(Piece::block).distinct().toList();
        list(out, "palette", 10, palette.size());
        for (String block : palette) {
          tag(out, 8, "Name");
          out.writeUTF("minecraft:" + block);
          out.writeByte(0);
        }
        list(out, "blocks", 10, parts.size());
        for (Piece piece : parts) {
          vector(out, "pos", piece.x, piece.y, piece.z);
          tag(out, 3, "state");
          out.writeInt(palette.indexOf(piece.block));
          if (piece.block.equals("chest")) {
            tag(out, 10, "nbt");
            tag(out, 8, "id");
            out.writeUTF("minecraft:chest");
            list(out, "Items", 10, 0);
            out.writeByte(0);
          }
          out.writeByte(0);
        }
        list(out, "entities", 10, 0);
        out.writeByte(0);
      }
      try {
        Files.move(temp, target);
      } catch (FileAlreadyExistsException ignored) {
      }
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static void tag(DataOutputStream out, int type, String name) throws IOException {
    out.writeByte(type);
    out.writeUTF(name);
  }

  private static void list(DataOutputStream out, String name, int element, int size)
      throws IOException {
    tag(out, 9, name);
    out.writeByte(element);
    out.writeInt(size);
  }

  private static void vector(DataOutputStream out, String name, int x, int y, int z)
      throws IOException {
    list(out, name, 3, 3);
    out.writeInt(x);
    out.writeInt(y);
    out.writeInt(z);
  }
}
