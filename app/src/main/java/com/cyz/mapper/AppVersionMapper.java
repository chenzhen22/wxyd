package com.cyz.mapper;

import com.cyz.pojo.AppVersion;
import org.apache.ibatis.annotations.*;

import java.util.List;

/**
 * 安卓 APK 版本表 Mapper（注解 SQL，小表无需 XML）。
 * 列别名 forceFlag 对齐 pojo(AppVersion.forceFlag)；pojo.forceFlag 语义=强制升级。
 */
@Mapper
public interface AppVersionMapper {

    @Insert("INSERT INTO app_version (version_code, version_name, force_flag, apk_path, file_size, md5, remark, create_user) " +
            "VALUES (#{versionCode}, #{versionName}, #{forceFlag}, #{apkPath}, #{fileSize}, #{md5}, #{remark}, #{createUser})")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(AppVersion v);

    @Update("UPDATE app_version SET version_name=#{versionName}, force_flag=#{forceFlag}, apk_path=#{apkPath}, " +
            "file_size=#{fileSize}, md5=#{md5}, remark=#{remark}, create_user=#{createUser}, create_time=NOW() " +
            "WHERE version_code=#{versionCode}")
    int updateByCode(AppVersion v);

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS forceFlag, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version ORDER BY version_code DESC")
    List<AppVersion> selectAll();

    @Select("SELECT MAX(version_code) FROM app_version")
    Integer selectMaxCode();

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS forceFlag, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version WHERE version_code=#{code}")
    AppVersion selectByCode(@Param("code") int code);

    @Select("SELECT id, version_code AS versionCode, version_name AS versionName, force_flag AS forceFlag, " +
            "apk_path AS apkPath, file_size AS fileSize, md5, remark, create_time AS createTime, create_user AS createUser " +
            "FROM app_version ORDER BY version_code DESC LIMIT 1")
    AppVersion selectLatest();

    @Delete("DELETE FROM app_version WHERE id=#{id}")
    int deleteById(@Param("id") Long id);
}
