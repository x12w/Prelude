//! 联网预测预留接口。原型不实现任何网络请求。
//!
//! 约定：
//! - 引擎主路径（query）永远不等网络；前端在后台线程调用 `Engine::cloud_query`，
//!   拿到结果后把云候选插入候选栏（通常第 2 位，带云图标）。
//! - 隐私模式、密码框、用户关闭联网时，引擎直接返回空，不构造请求。
//! - 请求只带当前输入码和最近 ≤32 字上文，不带用户词库与历史。

pub struct CloudRequest<'a> {
    pub input: &'a str,
    pub context: &'a str,
    pub scene: &'a str,
}

pub trait CloudPredictor: Send {
    fn predict(&self, req: &CloudRequest) -> Vec<String>;
}

pub struct NoCloud;

impl CloudPredictor for NoCloud {
    fn predict(&self, _: &CloudRequest) -> Vec<String> {
        Vec::new()
    }
}
