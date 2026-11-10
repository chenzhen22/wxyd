package com.cyz.mapper;

import com.cyz.pojo.AppVersion;
import org.apache.ibatis.annotations.*;

import java.util.List;

/**
 * 安卓 APK 版本表 Mapper（注解 SQL，小表无需 XML）。
 * mapUnderscoreToCamelCase 已开启：version_code → versionCode、force_flag → forceFlag。
 * 注意：列名 force_flag 映射到属性 forceFlag，为对齐 pojo(AppVersion.force) 在 SQL 里显式别名。
 */
@Mapper
public interface AppVersionMapper {

    @Insert("INSERT INTO app_version (version_code, version_name, force_flag, apk_path, file_size, md5, remark, create_user) " +
            "VALUES (#{versionCode}, #{versionName}, #{force}, #{apkPath}, #{fileSize}, #{md5}, #{remark}, #{createUser})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AppVersion v);

    @Update("UPDATE app_version SET version_name=#{versionName}, force_flag=#{force}, apk_path=#{apkPath}, " +
            "file_size=#{fileSize}, md5=#{md5}, remark=#{remark}, create_user=#{createUser}, create_time=NOW() " +
            "WHERE version_code=#{versionCode}")
    int updateByCode(AppVersion v);

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS force, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version ORDER BY version_code DESC")
    List<AppVersion> selectAll();

    @Select("SELECT MAX(version_code) FROM app_version")
    Integer selectMaxCode();

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS force, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version WHERE version_code=#{code}")
    AppVersion selectByCode(@Param("code") int code);

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS force, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version ORDER BY version_code DESC LIMIT 1")
    AppVersion selectLatest();

    @Delete("DELETE FROM app_version WHERE id=#{id}")
    int deleteById(@Param("id") Long id);
}
