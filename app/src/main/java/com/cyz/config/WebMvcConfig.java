package com.cyz.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    @Autowired
    private AuthInterceptor authInterceptor;

    @Autowired
    private com.cyz.filter.DoSuffixFilter doSuffixFilter;

    /** dataScan 图片落地目录（福利专区 /welfare-img/** 静态映射） */
    @Value("${wxyd.welfare.image-dir:/apps/shareFile/datascan}")
    private String welfareImageDir;

    /** .do 后缀过滤器注册为最高优先级，先于一切组件剥掉 .do 再进入 MVC */
    @Bean
    public FilterRegistrationBean<com.cyz.filter.DoSuffixFilter> doSuffixFilterRegistration() {
        FilterRegistrationBean<com.cyz.filter.DoSuffixFilter> reg = new FilterRegistrationBean<>(doSuffixFilter);
        reg.addUrlPatterns("/*");
        reg.setOrder(Ordered.HIGHEST_PRECEDENCE);
        reg.setName("doSuffixFilter");
        return reg;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 仅守护新增的管理端点；遗留外部入口（tbphx.do）、静态页、actuator 等不受影响，
        // 避免误拦截机器到机器的 transData 集成调用。
        registry.addInterceptor(authInterceptor)
                .addPathPatterns(
                        "/user/**", "/robot/**", "/javaapi/**", "/shellscript/**", "/note", "/note/**", "/dubbo/**",
                        "/archive/**",
                        "/share/**",
                        "/sql/**",
                        "/group/**",
                        "/menu/**",
                        "/radar/**",
                        "/patrol/**",
                        "/dayinfo/**",
                        "/gateway/**",
                        "/chatbot/**",
                        "/batch/**",
                        "/loginLog/**",
                        "/app/**",
                        // 运维管理台（/api/ops/**）：登录 + 管理员校验（OpsController 内二次校验 role==0）
                        "/ops/**", "/ops.html",
                        "/approveUser", "/rejectUser", "/deleteUser",
                        "/queryMessage", "/addMessage", "/delMessage"
                )
                // TRAE 个人版扫码回调：浏览器跳转无 Session（授权页新开 WebView），
                // 靠预置 state（10 分钟有效、单次消费）防伪造，放行登录拦截。
                .excludePathPatterns("/gateway/admin/trae/personal/callback");
        // 注意：/welfare/** 与 /welfare-img/** 不在拦截范围内——福利专区为公开只读
        // 数据（分享链接免登录查看），不含任何用户数据。
        // 注意：/apk/download/** 不在拦截范围内——匿名下载接口，供安卓 DownloadManager
        // （无 WebView 会话 Cookie）；仅按已入库 versionName 定位文件，不泄露目录结构。
    }

    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // 页面 HTML 一律 no-cache：菜单/模块结构随版本演进，浏览器缓存的旧 HTML 会与



        // 新版 JS 错配（如新菜单项指向旧 HTML 里不存在的模块盒，表现为点击页面空白）。



        // JS/CSS 仍走默认缓存，由 html 里的 ?v= 版本号控制更新。



        registry.addResourceHandler("/*.html")



                .addResourceLocations("classpath:/static/")



                .setCacheControl(org.springframework.http.CacheControl.noCache());



        // 福利专区图片：dataScan 已把正文图片下载到本地（按 topic_id 建子目录）。
        // 公开访问（分享链接免登录），仅暴露该目录内容；
        // ResourceHttpRequestHandler 会规范化路径并拒绝 ../ 越界，不会读到目录之外。
        String dir = welfareImageDir == null || welfareImageDir.trim().isEmpty()
                ? "/apps/shareFile/datascan" : welfareImageDir.trim();
        if (!dir.endsWith("/")) dir = dir + "/";
        registry.addResourceHandler("/welfare-img/**")
                .addResourceLocations("file:" + dir);
    }
}
