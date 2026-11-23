import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;

/** No API calls: identical host ProcessBuilder and isolated Docker image, known input. */
class JudgeControl {
    public static void main(String[] args) throws Exception {
        byte[] input="control\n".getBytes(StandardCharsets.UTF_8);
        var hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
        for(boolean old:List.of(true,false)) {
            var cmd=new ArrayList<>(List.of("docker","run","--rm","--pull=never","-i","--network=none","--read-only","--cap-drop=ALL","--security-opt=no-new-privileges","--user=10001:10001","alpine:3.21"));
            if(old)cmd.addAll(List.of("sh","-c","test \"$(sha256sum | cut -d' ' -f1)\" = \"$1\"","check",hash));else cmd.add("sha256sum");
            var p=new ProcessBuilder(cmd).redirectErrorStream(true).start();try(var in=p.getOutputStream()){in.write(input);}String out=new String(p.getInputStream().readAllBytes(),StandardCharsets.UTF_8).trim();int exit=p.waitFor();
            System.out.println((old?"registered-shell":"direct-sha256sum")+" exit="+exit+" output="+out);
            if(!old && (exit!=0||!hash.equals(out.split("\\s+")[0])||hash.equals("0".repeat(64))))throw new AssertionError();
        }
    }
}
