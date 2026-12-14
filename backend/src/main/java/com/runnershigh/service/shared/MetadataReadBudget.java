package com.runnershigh.service.shared;

import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** Per-read row budget. SQL requests one extra row to detect overflow, never silently truncates. */
public final class MetadataReadBudget {
    public static final class Exceeded extends IllegalStateException {public Exceeded(){super("observation_snapshot_budget_exceeded");}}
    private final int maximum;private int remaining;
    public MetadataReadBudget(int rows){if(rows<0||rows==Integer.MAX_VALUE)throw new IllegalArgumentException("invalid_metadata_read_budget");maximum=remaining=rows;}
    public int remaining(){return remaining;}public int consumed(){return maximum-remaining;}
    public void consume(int rows){if(rows<0)throw new IllegalArgumentException("invalid_metadata_read_count");if(rows>remaining)throw new Exceeded();remaining-=rows;}
    private String limited(String sql){String suffix=" FOR UPDATE";return (sql.endsWith(suffix)?sql.substring(0,sql.length()-suffix.length()):sql)+" LIMIT ? FOR UPDATE";}
    private Object[] args(Object[] input){Object[]result=Arrays.copyOf(input,input.length+1);result[input.length]=(long)remaining+1;return result;}
    private <T>List<T> debit(List<T> values){if(values.size()>remaining)throw new Exceeded();remaining-=values.size();return values;}
    public List<Map<String,Object>> rows(JdbcTemplate jdbc,String sql,Object...args){return debit(jdbc.queryForList(limited(sql),args(args)));}
    public <T>List<T> query(JdbcTemplate jdbc,String sql,RowMapper<T> mapper,Object...args){return debit(jdbc.query(limited(sql),mapper,args(args)));}
}
