package cn.fivecats.worldstage;

public record Condition(String id,String type,String target,double goal) {
    public boolean accepts(String event,String subject) {
        return type.equalsIgnoreCase(event) && (target.equals("*") || target.equalsIgnoreCase(subject));
    }
}

