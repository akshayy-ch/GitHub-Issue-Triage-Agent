package com.akshay.triageagent.sanitization;

import java.net.URI;
import java.text.Normalizer;
import java.util.*;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import com.akshay.triageagent.config.RepositoryProperties;

/** Discard ambiguous lines. Only inert text and verified references survive. */
public final class DraftSanitizer {
    public interface References {
        boolean issue(String number);
        boolean code(String path,String start,String end);
        String sha();
    }
    private static final Pattern AMBIGUOUS_LINES=Pattern.compile("(?i)\\blines? +[0-9]");
    private static final Pattern EXPLICIT=Pattern.compile(
            "(?i)\\bissue\\b\\s*+(?:number\\b\\s*+)?[:]?\\s*+\\(?\\s*+([0-9]++)\\)?");
    private static final Pattern COMMIT=Pattern.compile("(?i)(?<![\\p{L}\\p{N}])[a-f0-9]{7,64}(?![\\p{L}\\p{N}])");
    private static final Pattern BLOCK=Pattern.compile("^(?:[0-9]+[.)]|[-+])(?: |$)|^[-+0-9.]+(?: .*|$)");
    private static final Pattern AMBIGUOUS_ISSUE=Pattern.compile(
            "(?i)\\bissue\\b\\s*+(?:number\\b\\s*+)?[^\\p{L}\\p{N}\\s]*+\\p{N}");
    private static final Pattern ISSUE=Pattern.compile("(?i)(?:([a-z0-9_.-]+/[a-z0-9_.-]+))?#([1-9][0-9]{0,9})");
    private static final Pattern CODE=Pattern.compile("([\\p{L}0-9_./-]++)(?:(?:#L|:)([0-9]++)(?:-L?([0-9]++))?)?");
    private static final Pattern MENTION=Pattern.compile("@([A-Za-z0-9_-]++)(?:/([A-Za-z0-9_-]++))?");
    private static final Pattern PLAIN=Pattern.compile("[\\p{L}\\p{M}\\p{N}(),'\"!?+\\-]+");
    private final String repo;
    private final UnaryOperator<String> redactor;

    public DraftSanitizer(String repo,UnaryOperator<String> redactor) {
        this.repo=repo;
        this.redactor=redactor;
    }

    public String sanitize(String input,References refs) {
        if (input.length()>4000) return "";
        String text=clean(input,refs);
        return text.length()<=4000 && text.equals(clean(text,refs)) ? text : "";
    }

    private String clean(String input,References refs) {
        String normalized=Normalizer.normalize(input,Normalizer.Form.NFKC)
                .replace("\r\n","\n").replace('\r','\n').replace('\t',' ')
                .replaceAll("[\\p{Cf}\\p{Zl}\\p{Zp}\\p{Cc}&&[^\\n]]","")
                .replaceAll("\\p{Zs}"," ");
        String original=normalized;
        normalized=EXPLICIT.matcher(original).replaceAll(match -> {
            String value=match.group();
            boolean balanced=value.contains("(")==value.endsWith(")");
            int next=match.end();
            boolean complete=next==original.length() || Character.isWhitespace(original.charAt(next))
                    || ".,!?".indexOf(original.charAt(next))>=0
                    && (next+1==original.length() || Character.isWhitespace(original.charAt(next+1)));
            return balanced && complete && refs.issue(match.group(1)) ? "issue "+match.group(1) : "#invalid";
        });
        StringBuilder output=new StringBuilder();
        for (String raw : redactor.apply(normalized).replace("[redacted]","REDACTED").split("\n")) {
            String line=raw.strip();
            if (line.isEmpty() || AMBIGUOUS_LINES.matcher(line).find() || line.startsWith("/") || BLOCK.matcher(line).find()
                    || COMMIT.matcher(line).find()) continue;
            // Every explicit numeric form must now be a complete canonical reference.
            if (AMBIGUOUS_ISSUE.matcher(line.replaceAll("\\bissue [0-9]++(?=[.,!?]?(?: |$))","")).find())
                continue;
            var words=new ArrayList<String>();
            for (String token : line.split(" +")) {
                String word=word(token,refs);
                if (word==null) { words.clear(); break; }
                words.add(word);
            }
            if (!words.isEmpty()) {
                if (!output.isEmpty()) output.append('\n');
                output.append(String.join(" ",words));
            }
        }
        return output.toString();
    }

    private String word(String raw,References refs) {
        String token=raw.replaceFirst("[.,!?]$","");
        String suffix=raw.substring(token.length());
        if (PLAIN.matcher(token).matches() && !token.matches("(?i)[0-9a-f]{7,64}")) return raw;
        var mention=MENTION.matcher(token);
        if (mention.matches()) return "at "+mention.group(1)+(mention.group(2)==null?"":" team "+mention.group(2))+suffix;
        if (token.startsWith("https://")) {
            try {
                URI uri=URI.create(token);
                if (!"github.com".equals(uri.getRawAuthority()) || uri.getRawQuery()!=null
                        || repo==null || !RepositoryProperties.validFullName(repo)) return null;
                String[] parts=uri.getRawPath().split("/",5);
                if (parts.length!=5 || !repo.equalsIgnoreCase(parts[1]+"/"+parts[2])) return null;
                if (parts[3].equals("issues") && uri.getRawFragment()==null && refs.issue(parts[4]))
                    return "issue "+parts[4]+suffix;
                if (!parts[3].equals("blob") || refs.sha()==null || !parts[4].startsWith(refs.sha()+"/")) return null;
                token=parts[4].substring(refs.sha().length()+1)+(uri.getRawFragment()==null?"":"#"+uri.getRawFragment());
            } catch (IllegalArgumentException invalid) { return null; }
        }
        var issue=ISSUE.matcher(token);
        if (issue.matches() && (issue.group(1)==null || issue.group(1).equalsIgnoreCase(repo)) && refs.issue(issue.group(2)))
            return "issue "+issue.group(2)+suffix;
        var code=CODE.matcher(token);
        // A grounded path can still look like a host. Keep dotted paths in structured evidence only.
        if (!code.matches() || token.contains("_") || code.group(1).contains(".")
                || !refs.code(code.group(1),code.group(2),code.group(3))) return null;
        return token.replace("#L",":")+suffix;
    }
}
