// Run from VaultKeep: java tools/BuildIcons.java
import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.geom.RoundRectangle2D;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import javax.imageio.ImageIO;

class BuildIcons {
    static final String SRC = "composeApp/src/";
    static BufferedImage resize(BufferedImage source, int size, boolean round) {
        BufferedImage image = source;
        while (image.getWidth() > size) {
            int n = Math.max(image.getWidth()/2, size);
            var next = new BufferedImage(n,n, BufferedImage.TYPE_INT_ARGB);
            var g = next.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            if (round && n==size) {
                g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g.fill(new RoundRectangle2D.Double(0,0,n,n,n*.43,n*.43));
                g.setComposite(AlphaComposite.SrcIn);
            }
            g.drawImage(image,0,0,n,n,null);
            g.dispose();
            image = next;
        }
        return image;
    }
    static void png(String dest, BufferedImage image) throws IOException {
        var path = Path.of(dest);
        Files.createDirectories(path.getParent());
        ImageIO.write(image, "png", path.toFile());
    }
    public static void main(String[] args) throws IOException {
        var art = ImageIO.read(new File("artwork/alice.png"));
        if(art.getWidth()!=art.getHeight() || art.getWidth()<512) throw new IOException("Expected square art");
        png(SRC+"commonMain/composeResources/drawable/vault_alice.png",resize(art,192,false));
        var launcher = resize(art,384,false);
        png(SRC+"androidMain/res/drawable-nodpi/alice.png",launcher);
        // Themed launchers only use alpha. Map the dark ink and bow to the system tint.
        var mask = new BufferedImage(384,384, BufferedImage.TYPE_INT_ARGB);
        for(int y=0;y<384;y++) for(int x=0;x<384;x++) {
            var pixel = new Color(launcher.getRGB(x,y));
            int luma = (3*pixel.getRed()+6*pixel.getGreen()+pixel.getBlue())/10;
            int alpha = Math.min(255, Math.max(0, (150-luma)*5));
            mask.setRGB(x,y,(alpha<<24)|0xFFFFFF);
        }
        png(SRC+"androidMain/res/drawable-nodpi/alice_mono.png",mask);
        png(SRC+"desktopMain/resources/vaultkeep-alice.png",resize(art,256,true));
        int[] sizes = {16,20,24,32,40,48,64,96,128,256};
        int offset = 6+sizes.length*16;
        var dir=ByteBuffer.allocate(offset).order(ByteOrder.LITTLE_ENDIAN);
        dir.putShort((short)0).putShort((short)1).putShort((short)sizes.length);
        var payload = new ByteArrayOutputStream();
        for(int size:sizes) {
            var image=resize(art,size,true);
            if (size==16 || size==32 || size==48 || size==128)
                png("../browser-extension/icons/alice-"+size+".png",image);
            int start=payload.size();
            ImageIO.write(image,"png",payload);
            dir.put((byte)size).put((byte)size).putShort((short)0).putShort((short)1).putShort((short)32)
                .putInt(payload.size()-start).putInt(offset+start);
        }
        try(var out=Files.newOutputStream(Path.of("artwork/vaultkeep.ico"))) {
            out.write(dir.array());
            payload.writeTo(out);
        }
    }
}
